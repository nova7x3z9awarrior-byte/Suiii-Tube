package com.aistudio.newtube.auth

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import com.aistudio.newtube.data.local.ErrorLogDao
import com.aistudio.newtube.data.local.ErrorLogEntity
import com.aistudio.newtube.domain.model.PlaylistSummary
import com.aistudio.newtube.domain.model.VideoItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed class SignInFlowState {
    data object Idle : SignInFlowState()
    data object RequestingCode : SignInFlowState()
    data class WaitingForUser(
        val userCode: String,
        val verificationUrl: String,
        val qrActivationUrl: String,
        val remainingSeconds: Int,
        val statusText: String = "Tap Continue to approve access on Google, then return to SUII TUBE."
    ) : SignInFlowState()
    data class Success(val account: AccountSession) : SignInFlowState()
    data class Error(val message: String) : SignInFlowState()
}

/**
 * Manages persisted multi-account YouTube OAuth sessions, token refresh,
 * InnerTube authenticated feeds, and YTSignInPresenter device-code polling flow.
 */
class YouTubeAccountManager(
    private val context: Context,
    private val sessionStore: AccountSessionStore,
    private val signInService: SignInService,
    private val innerTubeClient: InnerTubeClient,
    private val errorLogDao: ErrorLogDao
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tokenMutex = Mutex()
    private var pollingJob: Job? = null

    private val _accounts = MutableStateFlow<List<AccountSession>>(emptyList())
    val accounts: StateFlow<List<AccountSession>> = _accounts.asStateFlow()

    private val _activeAccount = MutableStateFlow<AccountSession?>(null)
    val activeAccount: StateFlow<AccountSession?> = _activeAccount.asStateFlow()

    private val _signInState = MutableStateFlow<SignInFlowState>(SignInFlowState.Idle)
    val signInState: StateFlow<SignInFlowState> = _signInState.asStateFlow()

    private val _hasCustomOAuthConfig = MutableStateFlow(false)
    val hasCustomOAuthConfig: StateFlow<Boolean> = _hasCustomOAuthConfig.asStateFlow()

    init {
        reloadFromStore()
        resumePendingSignInIfAny()
    }

    fun reloadFromStore() {
        val snap = sessionStore.loadSnapshot()
        _accounts.value = snap.accounts
        _activeAccount.value = snap.accounts.firstOrNull { it.accountId == snap.activeAccountId }
            ?: snap.accounts.firstOrNull()
        _hasCustomOAuthConfig.value = signInService.resolveExplicitCredentials() != null
    }

    fun isSignedIn(): Boolean = _activeAccount.value != null

    fun saveCustomOAuthCredentials(clientId: String, clientSecret: String) {
        val snap = sessionStore.loadSnapshot()
        sessionStore.saveSnapshot(
            snap.copy(
                customClientId = clientId.trim(),
                customClientSecret = clientSecret.trim()
            )
        )
        _hasCustomOAuthConfig.value = signInService.resolveExplicitCredentials() != null
    }

    /**
     * Resumes an unexpired persisted device-code flow (e.g. after returning from Custom Tabs or
     * process recreation). Returns true if an active or resumed polling session exists.
     */
    fun resumePendingSignInIfAny(): Boolean {
        if (pollingJob?.isActive == true) {
            return true
        }
        val pending = sessionStore.loadPendingDeviceAuth() ?: return false
        if (pending.expiresAtEpochMs <= System.currentTimeMillis() + 5_000L) {
            sessionStore.savePendingDeviceAuth(null)
            return false
        }
        val credentials = OAuthClientCredentials(
            clientId = pending.clientId,
            clientSecret = pending.clientSecret
        )
        val flavor = runCatching { AuthEndpointFlavor.valueOf(pending.authFlavor) }
            .getOrDefault(AuthEndpointFlavor.YOUTUBE_TV)
        launchPollingLoop(pending, credentials, flavor)
        return true
    }

    fun startDeviceCodeSignIn() {
        cancelDeviceCodeSignIn()
        _signInState.value = SignInFlowState.RequestingCode

        pollingJob = scope.launch {
            val credResult = signInService.resolveOrFetchClientCredentials()
            if (credResult.isFailure) {
                val msg = credResult.exceptionOrNull()?.message
                    ?: "Could not reach YouTube authentication service."
                logAuthError("CredentialResolution", msg)
                _signInState.value = SignInFlowState.Error(msg)
                return@launch
            }

            val credentials = credResult.getOrThrow()
            val codeResult = signInService.requestDeviceCode(credentials)
            if (codeResult.isFailure) {
                val msg = codeResult.exceptionOrNull()?.message ?: "Failed to request sign-in code"
                logAuthError("DeviceCodeRequest", msg)
                _signInState.value = SignInFlowState.Error(msg)
                return@launch
            }

            val codeData = codeResult.getOrThrow()
            val flavor = runCatching { AuthEndpointFlavor.valueOf(codeData.authFlavor) }
                .getOrDefault(AuthEndpointFlavor.YOUTUBE_TV)
            val qrUrl = "${SignInService.YT_QR_ACTIVATE_PREFIX}${codeData.userCode.replace(" ", "-")}"
            val pending = PendingDeviceAuth(
                deviceCode = codeData.deviceCode,
                userCode = codeData.userCode,
                verificationUrl = codeData.verificationUrl,
                qrActivationUrl = qrUrl,
                clientId = credentials.clientId,
                clientSecret = credentials.clientSecret,
                authFlavor = flavor.name,
                expiresAtEpochMs = System.currentTimeMillis() + (codeData.expiresInSeconds * 1000L),
                intervalSeconds = codeData.intervalSeconds.coerceAtLeast(5)
            )
            sessionStore.savePendingDeviceAuth(pending)
            runPollingLoop(pending, credentials, flavor)
        }
    }

    private fun launchPollingLoop(
        pending: PendingDeviceAuth,
        credentials: OAuthClientCredentials,
        flavor: AuthEndpointFlavor
    ) {
        pollingJob?.cancel()
        pollingJob = scope.launch {
            runPollingLoop(pending, credentials, flavor)
        }
    }

    private suspend fun kotlinx.coroutines.CoroutineScope.runPollingLoop(
        pending: PendingDeviceAuth,
        credentials: OAuthClientCredentials,
        flavor: AuthEndpointFlavor
    ) {
        var pollIntervalSec = pending.intervalSeconds.coerceAtLeast(5)
        while (isActive) {
            val remainingSec = ((pending.expiresAtEpochMs - System.currentTimeMillis()) / 1000L).toInt()
            if (remainingSec <= 0) {
                sessionStore.savePendingDeviceAuth(null)
                _signInState.value = SignInFlowState.Error("Sign-in code expired. Request a new code.")
                break
            }

            _signInState.value = SignInFlowState.WaitingForUser(
                userCode = pending.userCode,
                verificationUrl = pending.verificationUrl,
                qrActivationUrl = pending.qrActivationUrl,
                remainingSeconds = remainingSec
            )

            delay(pollIntervalSec * 1000L)
            if (!isActive) break

            when (val outcome = signInService.pollDeviceToken(credentials, pending.deviceCode, flavor)) {
                is TokenPollOutcome.Pending -> Unit
                is TokenPollOutcome.SlowDown -> {
                    pollIntervalSec += 5
                }
                is TokenPollOutcome.Denied -> {
                    sessionStore.savePendingDeviceAuth(null)
                    _signInState.value = SignInFlowState.Error("Sign-in was declined in browser.")
                    break
                }
                is TokenPollOutcome.Expired -> {
                    sessionStore.savePendingDeviceAuth(null)
                    _signInState.value = SignInFlowState.Error("Sign-in code expired. Request a new code.")
                    break
                }
                is TokenPollOutcome.Failed -> {
                    sessionStore.savePendingDeviceAuth(null)
                    logAuthError("TokenPoll", outcome.message)
                    _signInState.value = SignInFlowState.Error(outcome.message)
                    break
                }
                is TokenPollOutcome.Authorized -> {
                    sessionStore.savePendingDeviceAuth(null)
                    val tokens = outcome.tokens
                    val profile = signInService.fetchYouTubeProfile(tokens.accessToken)
                    val session = AccountSession(
                        accountId = profile.accountId,
                        channelName = profile.channelName,
                        handle = profile.handle,
                        avatarUrl = profile.avatarUrl,
                        accessToken = tokens.accessToken,
                        refreshToken = tokens.refreshToken,
                        expiresAtEpochMs = System.currentTimeMillis() + (tokens.expiresInSeconds * 1000L),
                        clientId = credentials.clientId,
                        clientSecret = credentials.clientSecret,
                        authEndpointFlavor = flavor.name
                    )
                    persistNewSession(session)
                    _signInState.value = SignInFlowState.Success(session)
                    break
                }
            }
        }
    }

    fun cancelDeviceCodeSignIn() {
        pollingJob?.cancel()
        pollingJob = null
        sessionStore.savePendingDeviceAuth(null)
        if (_signInState.value !is SignInFlowState.Idle) {
            _signInState.value = SignInFlowState.Idle
        }
    }

    fun acknowledgeSignInFinished() {
        if (_signInState.value is SignInFlowState.Success) {
            _signInState.value = SignInFlowState.Idle
        }
    }

    fun launchVerificationInCustomTab(activityContext: Context, url: String) {
        val uri = Uri.parse(url)
        val customTabLaunched = runCatching {
            val intent = CustomTabsIntent.Builder()
                .setShowTitle(true)
                .build()
            intent.launchUrl(activityContext, uri)
            true
        }.getOrDefault(false)

        if (!customTabLaunched) {
            runCatching {
                activityContext.startActivity(
                    Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
    }

    fun switchAccount(accountId: String) {
        val snap = sessionStore.loadSnapshot()
        if (snap.accounts.none { it.accountId == accountId }) return
        sessionStore.saveSnapshot(snap.copy(activeAccountId = accountId))
        reloadFromStore()
    }

    fun signOut(accountId: String? = _activeAccount.value?.accountId) {
        if (accountId == null) return
        val snap = sessionStore.loadSnapshot()
        val remaining = snap.accounts.filterNot { it.accountId == accountId }
        val nextActive = if (snap.activeAccountId == accountId) {
            remaining.firstOrNull()?.accountId
        } else snap.activeAccountId
        sessionStore.saveSnapshot(
            snap.copy(accounts = remaining, activeAccountId = nextActive)
        )
        reloadFromStore()
        _signInState.value = SignInFlowState.Idle
    }

    suspend fun getValidAccessToken(): String? = tokenMutex.withLock {
        val current = _activeAccount.value ?: return@withLock null
        val marginMs = 90_000L
        if (System.currentTimeMillis() + marginMs < current.expiresAtEpochMs && current.accessToken.isNotBlank()) {
            return@withLock current.accessToken
        }
        if (current.refreshToken.isBlank()) return@withLock null

        val sessionCreds = if (current.clientId.isNotBlank() && current.clientSecret.isNotBlank()) {
            OAuthClientCredentials(current.clientId, current.clientSecret)
        } else {
            signInService.resolveOrFetchClientCredentials().getOrNull() ?: return@withLock null
        }

        val flavor = runCatching { AuthEndpointFlavor.valueOf(current.authEndpointFlavor) }
            .getOrDefault(AuthEndpointFlavor.YOUTUBE_TV)

        val refreshed = signInService.refreshAccessToken(sessionCreds, current.refreshToken, flavor).getOrNull()
        if (refreshed != null) {
            val updated = current.copy(
                accessToken = refreshed.accessToken,
                refreshToken = refreshed.refreshToken.ifBlank { current.refreshToken },
                expiresAtEpochMs = System.currentTimeMillis() + (refreshed.expiresInSeconds * 1000L),
                clientId = sessionCreds.clientId,
                clientSecret = sessionCreds.clientSecret,
                updatedAtEpochMs = System.currentTimeMillis()
            )
            persistNewSession(updated)
            return@withLock updated.accessToken
        }
        null
    }

    suspend fun fetchSignedInHomeFeed(): List<VideoItem> {
        val token = getValidAccessToken() ?: return emptyList()
        return innerTubeClient.fetchBrowseVideos("FEwhat_to_watch", token)
    }

    suspend fun fetchSignedInSubscriptionsFeed(): List<VideoItem> {
        val token = getValidAccessToken() ?: return emptyList()
        return innerTubeClient.fetchBrowseVideos("FEsubscriptions", token)
    }

    suspend fun fetchSignedInHistory(): List<VideoItem> {
        val token = getValidAccessToken() ?: return emptyList()
        return innerTubeClient.fetchBrowseVideos("FEhistory", token)
    }

    suspend fun fetchSignedInWatchLater(): List<VideoItem> {
        val token = getValidAccessToken() ?: return emptyList()
        return innerTubeClient.fetchBrowseVideos("VLWL", token)
    }

    suspend fun fetchSignedInPlaylists(): List<PlaylistSummary> {
        val token = getValidAccessToken() ?: return emptyList()
        return innerTubeClient.fetchUserPlaylists(token)
    }

    private fun persistNewSession(session: AccountSession) {
        val snap = sessionStore.loadSnapshot()
        val updatedList = snap.accounts.filterNot { it.accountId == session.accountId } + session
        sessionStore.saveSnapshot(
            snap.copy(
                accounts = updatedList,
                activeAccountId = session.accountId
            )
        )
        _accounts.value = updatedList
        _activeAccount.value = session
    }

    private suspend fun logAuthError(tag: String, message: String) {
        withContext(Dispatchers.IO) {
            runCatching {
                errorLogDao.insert(ErrorLogEntity(tag = "Auth:$tag", message = message.take(240)))
            }
        }
    }
}
