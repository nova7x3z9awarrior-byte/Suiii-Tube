package com.aistudio.newtube.auth

import android.os.Build
import com.aistudio.newtube.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

enum class AuthEndpointFlavor {
    YOUTUBE_TV,
    GOOGLE_OAUTH
}

data class OAuthClientCredentials(
    val clientId: String,
    val clientSecret: String,
    val source: String = "tvhtml5"
)

@Serializable
data class DeviceCodeResponse(
    @SerialName("device_code") val deviceCode: String,
    @SerialName("user_code") val userCode: String,
    @SerialName("verification_url") val verificationUrl: String = "",
    @SerialName("expires_in") val expiresInSeconds: Int = 1800,
    @SerialName("interval") val intervalSeconds: Int = 5,
    val authFlavor: String = AuthEndpointFlavor.YOUTUBE_TV.name
)

@Serializable
data class OAuthTokenResponse(
    @SerialName("access_token") val accessToken: String = "",
    @SerialName("refresh_token") val refreshToken: String = "",
    @SerialName("expires_in") val expiresInSeconds: Long = 3600L,
    @SerialName("token_type") val tokenType: String = "Bearer",
    val error: String? = null,
    @SerialName("error_description") val errorDescription: String? = null
)

sealed class TokenPollOutcome {
    data class Authorized(val tokens: OAuthTokenResponse) : TokenPollOutcome()
    data object Pending : TokenPollOutcome()
    data object SlowDown : TokenPollOutcome()
    data object Denied : TokenPollOutcome()
    data object Expired : TokenPollOutcome()
    data class Failed(val message: String) : TokenPollOutcome()
}

data class YouTubeProfileInfo(
    val accountId: String,
    val channelName: String,
    val handle: String,
    val avatarUrl: String
)

/**
 * Implements YouTube TV / Limited-Input OAuth 2.0 Device Authorization Grant matching
 * NewTube / SmartTube SignInService architecture:
 * 1. Uses explicit BuildConfig or custom OAuth credentials if provided, OR dynamically extracts
 *    YouTube's active TVHTML5 OAuth client credentials from https://www.youtube.com/tv.
 * 2. Requests a real device/user activation code from YouTube/Google OAuth2 device endpoint.
 * 3. Polls for token approval and fetches YouTube account metadata via InnerTube accounts_list.
 */
class SignInService(
    private val httpClient: OkHttpClient,
    private val sessionStore: AccountSessionStore
) {
    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    private var cachedTvCredentials: OAuthClientCredentials? = null

    fun resolveExplicitCredentials(): OAuthClientCredentials? {
        val buildId = BuildConfig.YOUTUBE_OAUTH_CLIENT_ID.trim()
        val buildSecret = BuildConfig.YOUTUBE_OAUTH_CLIENT_SECRET.trim()
        if (buildId.isNotEmpty() && buildSecret.isNotEmpty()) {
            return OAuthClientCredentials(buildId, buildSecret, source = "build_config")
        }
        val snap = sessionStore.loadSnapshot()
        val storedId = snap.customClientId.trim()
        val storedSecret = snap.customClientSecret.trim()
        if (storedId.isNotEmpty() && storedSecret.isNotEmpty()) {
            return OAuthClientCredentials(storedId, storedSecret, source = "custom_override")
        }
        return null
    }

    suspend fun resolveOrFetchClientCredentials(): Result<OAuthClientCredentials> =
        withContext(Dispatchers.IO) {
            resolveExplicitCredentials()?.let { return@withContext Result.success(it) }
            cachedTvCredentials?.let { return@withContext Result.success(it) }

            runCatching {
                val tvReq = Request.Builder()
                    .url(YOUTUBE_TV_URL)
                    .header("User-Agent", COBALT_TV_USER_AGENT)
                    .header("Accept-Language", "en-US,en;q=0.9")
                    .get()
                    .build()

                val html = httpClient.newCall(tvReq).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        error("Unable to reach YouTube TV auth service (HTTP ${resp.code})")
                    }
                    resp.body?.string().orEmpty()
                }

                // First check if credentials appear inline in TV HTML / ytcfg
                extractTvOAuthCredentials(html)?.let { inlineCreds ->
                    cachedTvCredentials = inlineCreds
                    return@runCatching inlineCreds
                }

                val candidateScripts = extractTvScriptUrls(html)
                if (candidateScripts.isEmpty()) {
                    error("Could not locate YouTube TV client script bundle")
                }

                for (scriptUrl in candidateScripts) {
                    val scriptReq = Request.Builder()
                        .url(scriptUrl)
                        .header("User-Agent", COBALT_TV_USER_AGENT)
                        .get()
                        .build()
                    val scriptBody = runCatching {
                        httpClient.newCall(scriptReq).execute().use { resp ->
                            if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
                        }
                    }.getOrDefault("")

                    val extracted = extractTvOAuthCredentials(scriptBody)
                    if (extracted != null) {
                        cachedTvCredentials = extracted
                        return@runCatching extracted
                    }
                }

                error("Unable to resolve YouTube TV client configuration from youtube.com/tv")
            }
        }

    suspend fun requestDeviceCode(credentials: OAuthClientCredentials): Result<DeviceCodeResponse> =
        withContext(Dispatchers.IO) {
            val deviceId = sessionStore.getOrCreateDeviceId()
            val deviceModel = "ytlr::${Build.MANUFACTURER}_${Build.MODEL}".take(64)

            if (credentials.source == "tvhtml5") {
                val ytResult = postDeviceCode(
                    endpoint = YOUTUBE_DEVICE_CODE_ENDPOINT,
                    form = FormBody.Builder()
                        .add("client_id", credentials.clientId)
                        .add("scope", YOUTUBE_TV_SCOPE)
                        .add("device_id", deviceId)
                        .add("device_model", deviceModel)
                        .build(),
                    flavor = AuthEndpointFlavor.YOUTUBE_TV
                )
                if (ytResult.isSuccess) return@withContext ytResult
            }

            postDeviceCode(
                endpoint = GOOGLE_DEVICE_CODE_ENDPOINT,
                form = FormBody.Builder()
                    .add("client_id", credentials.clientId)
                    .add("scope", YOUTUBE_SCOPE)
                    .build(),
                flavor = AuthEndpointFlavor.GOOGLE_OAUTH
            )
        }

    private fun postDeviceCode(
        endpoint: String,
        form: FormBody,
        flavor: AuthEndpointFlavor
    ): Result<DeviceCodeResponse> = runCatching {
        val req = Request.Builder()
            .url(endpoint)
            .header("User-Agent", COBALT_TV_USER_AGENT)
            .post(form)
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val parsedErr = runCatching { json.decodeFromString<OAuthTokenResponse>(raw) }.getOrNull()
                error(parsedErr?.errorDescription ?: parsedErr?.error ?: "Device code request failed (HTTP ${resp.code})")
            }
            val decoded = json.decodeFromString<DeviceCodeResponse>(raw)
            val normalizedUrl = decoded.verificationUrl.ifBlank { YT_ACTIVATE_URL }
            decoded.copy(
                verificationUrl = normalizedUrl,
                authFlavor = flavor.name
            )
        }
    }

    suspend fun pollDeviceToken(
        credentials: OAuthClientCredentials,
        deviceCode: String,
        authFlavor: AuthEndpointFlavor = AuthEndpointFlavor.YOUTUBE_TV
    ): TokenPollOutcome = withContext(Dispatchers.IO) {
        runCatching {
            val endpoint = when (authFlavor) {
                AuthEndpointFlavor.YOUTUBE_TV -> YOUTUBE_TOKEN_ENDPOINT
                AuthEndpointFlavor.GOOGLE_OAUTH -> GOOGLE_TOKEN_ENDPOINT
            }
            val form = buildTokenPollForm(credentials, deviceCode, authFlavor)
            val req = Request.Builder()
                .url(endpoint)
                .header("User-Agent", COBALT_TV_USER_AGENT)
                .post(form)
                .build()

            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val parsed = json.decodeFromString<OAuthTokenResponse>(raw)
                when {
                    resp.isSuccessful && parsed.accessToken.isNotBlank() -> TokenPollOutcome.Authorized(parsed)
                    parsed.error == "authorization_pending" -> TokenPollOutcome.Pending
                    parsed.error == "slow_down" -> TokenPollOutcome.SlowDown
                    parsed.error == "access_denied" -> TokenPollOutcome.Denied
                    parsed.error == "expired_token" -> TokenPollOutcome.Expired
                    else -> TokenPollOutcome.Failed(parsed.errorDescription ?: parsed.error ?: "HTTP ${resp.code}")
                }
            }
        }.getOrElse { err ->
            TokenPollOutcome.Failed(err.message ?: "Network error while checking sign-in status")
        }
    }

    internal fun buildTokenPollForm(
        credentials: OAuthClientCredentials,
        deviceCode: String,
        authFlavor: AuthEndpointFlavor
    ): FormBody {
        val (grantType, codeParamName) = when (authFlavor) {
            AuthEndpointFlavor.YOUTUBE_TV -> YOUTUBE_DEVICE_GRANT_TYPE to "code"
            AuthEndpointFlavor.GOOGLE_OAUTH -> GOOGLE_DEVICE_GRANT_TYPE to "device_code"
        }
        return FormBody.Builder()
            .add("client_id", credentials.clientId)
            .add("client_secret", credentials.clientSecret)
            .add(codeParamName, deviceCode)
            .add("grant_type", grantType)
            .build()
    }

    suspend fun refreshAccessToken(
        credentials: OAuthClientCredentials,
        refreshToken: String,
        authFlavor: AuthEndpointFlavor = AuthEndpointFlavor.YOUTUBE_TV
    ): Result<OAuthTokenResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val endpoint = when (authFlavor) {
                AuthEndpointFlavor.YOUTUBE_TV -> YOUTUBE_TOKEN_ENDPOINT
                AuthEndpointFlavor.GOOGLE_OAUTH -> GOOGLE_TOKEN_ENDPOINT
            }
            val form = FormBody.Builder()
                .add("client_id", credentials.clientId)
                .add("client_secret", credentials.clientSecret)
                .add("refresh_token", refreshToken)
                .add("grant_type", "refresh_token")
                .build()
            val req = Request.Builder()
                .url(endpoint)
                .header("User-Agent", COBALT_TV_USER_AGENT)
                .post(form)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val parsed = json.decodeFromString<OAuthTokenResponse>(raw)
                if (!resp.isSuccessful || parsed.accessToken.isBlank()) {
                    error(parsed.errorDescription ?: parsed.error ?: "Token refresh failed (HTTP ${resp.code})")
                }
                parsed
            }
        }
    }

    suspend fun fetchYouTubeProfile(accessToken: String): YouTubeProfileInfo = withContext(Dispatchers.IO) {
        runCatching {
            val bodyJson = """
                {
                  "context": {
                    "client": {
                      "clientName": "TVHTML5",
                      "clientVersion": "7.20241201.18.00",
                      "hl": "en",
                      "gl": "US"
                    }
                  }
                }
            """.trimIndent()
            val req = Request.Builder()
                .url("https://www.youtube.com/youtubei/v1/account/accounts_list")
                .header("Authorization", "Bearer $accessToken")
                .post(bodyJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("Profile HTTP ${resp.code}")
                val root = json.parseToJsonElement(raw).jsonObject
                extractProfileFromAccountsList(root)
            }
        }.getOrElse {
            YouTubeProfileInfo(
                accountId = "yt_${accessToken.hashCode().toUInt()}",
                channelName = "YouTube Account",
                handle = "",
                avatarUrl = ""
            )
        }
    }

    private fun extractProfileFromAccountsList(root: JsonObject): YouTubeProfileInfo {
        val accountItems = mutableListOf<JsonObject>()
        collectObjectsByKey(root, "accountItemRenderer", accountItems)
        val first = accountItems.firstOrNull()
        val name = first?.get("accountName")?.jsonObject?.let { textFromRuns(it) }
            ?.takeIf { it.isNotBlank() } ?: "YouTube Account"
        val handle = first?.get("channelHandle")?.jsonObject?.let { textFromRuns(it) }.orEmpty()
        val avatar = first?.get("accountPhoto")?.jsonObject
            ?.get("thumbnails")?.jsonArray
            ?.lastOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull.orEmpty()
        val pageId = first?.get("serviceEndpoint")?.jsonObject
            ?.toString()?.let { s ->
                Regex("\"obfuscatedGaiaId\":\"([^\"]+)\"").find(s)?.groupValues?.getOrNull(1)
            }.orEmpty()
        val accountId = pageId.ifBlank { handle.ifBlank { name } }
        return YouTubeProfileInfo(
            accountId = accountId,
            channelName = name,
            handle = handle,
            avatarUrl = avatar
        )
    }

    private fun textFromRuns(obj: JsonObject): String {
        obj["simpleText"]?.jsonPrimitive?.contentOrNull?.let { return it }
        val runs = obj["runs"] as? JsonArray ?: return ""
        return runs.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }.joinToString("")
    }

    private fun collectObjectsByKey(element: Any, targetKey: String, out: MutableList<JsonObject>) {
        when (element) {
            is JsonObject -> {
                element.forEach { (k, v) ->
                    if (k == targetKey && v is JsonObject) {
                        out.add(v)
                    } else {
                        collectObjectsByKey(v, targetKey, out)
                    }
                }
            }
            is JsonArray -> element.forEach { collectObjectsByKey(it, targetKey, out) }
        }
    }

    companion object {
        const val YT_ACTIVATE_URL = "https://yt.be/activate"
        const val YT_QR_ACTIVATE_PREFIX = "https://youtube.com/qr/activate/"

        private const val YOUTUBE_TV_URL = "https://www.youtube.com/tv"
        private const val COBALT_TV_USER_AGENT =
            "Mozilla/5.0 (PS4; Leanback Shell) Cobalt/26.lts.0-qa; compatible;"

        private const val YOUTUBE_DEVICE_CODE_ENDPOINT = "https://www.youtube.com/o/oauth2/device/code"
        private const val YOUTUBE_TOKEN_ENDPOINT = "https://www.youtube.com/o/oauth2/token"
        private const val YOUTUBE_DEVICE_GRANT_TYPE = "http://oauth.net/grant_type/device/1.0"
        private const val YOUTUBE_TV_SCOPE =
            "http://gdata.youtube.com https://www.googleapis.com/auth/youtube"

        private const val GOOGLE_DEVICE_CODE_ENDPOINT = "https://oauth2.googleapis.com/device/code"
        private const val GOOGLE_TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token"
        private const val GOOGLE_DEVICE_GRANT_TYPE = "urn:ietf:params:oauth:grant-type:device_code"
        private const val YOUTUBE_SCOPE = "https://www.googleapis.com/auth/youtube"

        internal fun extractTvScriptUrls(html: String): List<String> {
            val urls = linkedSetOf<String>()
            val scriptPatterns = listOf(
                Regex("""id\s*=\s*["']base-js["'][^>]*src\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE),
                Regex("""src\s*=\s*["']([^"']*tv-player[^"']*\.js)["']""", RegexOption.IGNORE_CASE),
                Regex("""src\s*=\s*["']([^"']*base[^"']*\.js)["']""", RegexOption.IGNORE_CASE),
                Regex(""""jsUrl"\s*:\s*"([^"]+\.js)""""),
                Regex("""src\s*=\s*["'](/s/player/[^"']+\.js)["']""")
            )
            for (regex in scriptPatterns) {
                regex.findAll(html).forEach { match ->
                    val raw = match.groupValues.getOrNull(1)?.replace("\\/", "/")?.trim().orEmpty()
                    if (raw.isNotBlank()) {
                        val normalized = when {
                            raw.startsWith("https://") || raw.startsWith("http://") -> raw
                            raw.startsWith("//") -> "https:$raw"
                            raw.startsWith("/") -> "https://www.youtube.com$raw"
                            else -> "https://www.youtube.com/$raw"
                        }
                        urls.add(normalized)
                    }
                }
            }
            return urls.toList()
        }

        internal fun extractTvOAuthCredentials(scriptText: String): OAuthClientCredentials? {
            if (scriptText.isBlank()) return null

            val structuredPatterns = listOf(
                Regex("""clientId\s*:\s*["']([0-9]+-[0-9A-Za-z_-]+\.apps\.googleusercontent\.com)["'][^}]{0,260}?clientSecret\s*:\s*["']([0-9A-Za-z_-]{16,})["']"""),
                Regex("""clientSecret\s*:\s*["']([0-9A-Za-z_-]{16,})["'][^}]{0,260}?clientId\s*:\s*["']([0-9]+-[0-9A-Za-z_-]+\.apps\.googleusercontent\.com)["']"""),
                Regex(""""client_id"\s*:\s*"([0-9]+-[0-9A-Za-z_-]+\.apps\.googleusercontent\.com)"[^}]{0,260}?"client_secret"\s*:\s*"([0-9A-Za-z_-]{16,})""""),
                Regex("""client_id\s*=\s*["']([0-9]+-[0-9A-Za-z_-]+\.apps\.googleusercontent\.com)["'][^;]{0,260}?client_secret\s*=\s*["']([0-9A-Za-z_-]{16,})["']""")
            )

            structuredPatterns.forEachIndexed { index, regex ->
                val match = regex.find(scriptText)
                if (match != null) {
                    val id = if (index == 1) match.groupValues[2] else match.groupValues[1]
                    val secret = if (index == 1) match.groupValues[1] else match.groupValues[2]
                    if (id.isNotBlank() && secret.isNotBlank()) {
                        return OAuthClientCredentials(id, secret, source = "tvhtml5")
                    }
                }
            }

            // Fallback proximity scan: locate TV apps.googleusercontent.com clientId and nearby secret literal
            val clientIdRegex = Regex("""["']([0-9]+-[0-9A-Za-z_-]+\.apps\.googleusercontent\.com)["']""")
            val secretLiteralRegex = Regex("""["']((?:GOCSPX-)?[0-9A-Za-z_-]{24,})["']""")
            for (idMatch in clientIdRegex.findAll(scriptText)) {
                val id = idMatch.groupValues[1]
                val windowStart = (idMatch.range.first - 220).coerceAtLeast(0)
                val windowEnd = (idMatch.range.last + 220).coerceAtMost(scriptText.length)
                val window = scriptText.substring(windowStart, windowEnd)
                val candidate = secretLiteralRegex.findAll(window)
                    .map { it.groupValues[1] }
                    .firstOrNull { !it.endsWith(".apps.googleusercontent.com") && it != id }
                if (!candidate.isNullOrBlank()) {
                    return OAuthClientCredentials(id, candidate, source = "tvhtml5")
                }
            }
            return null
        }
    }
}
