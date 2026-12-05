package com.aistudio.newtube.auth

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aistudio.newtube.NewTubeApplication
import com.aistudio.newtube.domain.model.AppSettings
import com.aistudio.newtube.domain.model.ThemeMode
import com.aistudio.newtube.ui.theme.NewTubeTheme
import kotlinx.coroutines.delay

/**
 * Dedicated YouTube Device-Code Sign-In activity following NewTube's MobileSignInActivity pattern.
 * Automatically requests or resumes an authorization code via SignInService, displays the code
 * with Continue opening Google/YouTube's activation page in Chrome Custom Tabs, and completes
 * once polling detects approval.
 */
class MobileSignInActivity : ComponentActivity() {

    private lateinit var accountManager: YouTubeAccountManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as NewTubeApplication).appContainer
        accountManager = container.accountManager

        val resumed = accountManager.resumePendingSignInIfAny()
        val currentState = accountManager.signInState.value
        if (!resumed && (currentState is SignInFlowState.Idle || currentState is SignInFlowState.Error || currentState is SignInFlowState.Success)) {
            accountManager.startDeviceCodeSignIn()
        }

        setContent {
            val settings by container.settingsDataStore.settings.collectAsStateWithLifecycle(
                initialValue = AppSettings(themeMode = ThemeMode.DARK)
            )
            val signInState by accountManager.signInState.collectAsStateWithLifecycle()

            LaunchedEffect(signInState) {
                if (signInState is SignInFlowState.Success) {
                    delay(700)
                    accountManager.acknowledgeSignInFinished()
                    setResult(RESULT_OK)
                    finish()
                }
            }

            BackHandler {
                accountManager.cancelDeviceCodeSignIn()
                finish()
            }

            NewTubeTheme(themeMode = settings.themeMode) {
                MobileSignInScreen(
                    signInState = signInState,
                    onCopyCode = { code ->
                        copyCodeToClipboard(this, code)
                        Toast.makeText(this, "Code $code copied", Toast.LENGTH_SHORT).show()
                    },
                    onContinue = { userCode, verificationUrl ->
                        copyCodeToClipboard(this, userCode)
                        Toast.makeText(this, "Code copied — enter it on Google Sign-In", Toast.LENGTH_SHORT).show()
                        accountManager.launchVerificationInCustomTab(this, verificationUrl)
                    },
                    onRetry = { accountManager.startDeviceCodeSignIn() },
                    onSaveCustomOAuth = { id, secret ->
                        accountManager.saveCustomOAuthCredentials(id, secret)
                        accountManager.startDeviceCodeSignIn()
                    },
                    onCancel = {
                        accountManager.cancelDeviceCodeSignIn()
                        finish()
                    }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (::accountManager.isInitialized) {
            accountManager.resumePendingSignInIfAny()
        }
    }

    private fun copyCodeToClipboard(context: Context, code: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("YouTube Activation Code", code))
    }

    companion object {
        fun createIntent(context: Context): Intent =
            Intent(context, MobileSignInActivity::class.java)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MobileSignInScreen(
    signInState: SignInFlowState,
    onCopyCode: (String) -> Unit,
    onContinue: (String, String) -> Unit,
    onRetry: () -> Unit,
    onSaveCustomOAuth: (String, String) -> Unit,
    onCancel: () -> Unit
) {
    var showCustomOAuthDialog by remember { mutableStateOf(false) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                ),
                navigationIcon = {
                    IconButton(
                        onClick = onCancel,
                        modifier = Modifier.testTag("mobile_signin_back_button")
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Cancel sign in")
                    }
                },
                title = { Text("Sign in to YouTube") }
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 520.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        when (signInState) {
                            SignInFlowState.Idle, SignInFlowState.RequestingCode -> {
                                CircularProgressIndicator(modifier = Modifier.size(44.dp))
                                Spacer(Modifier.height(18.dp))
                                Text(
                                    text = "Requesting authorization code...",
                                    style = MaterialTheme.typography.titleMedium,
                                    textAlign = TextAlign.Center
                                )
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    text = "Connecting to YouTube authentication service",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center
                                )
                            }

                            is SignInFlowState.WaitingForUser -> {
                                Text(
                                    text = "Link Your YouTube Account",
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    textAlign = TextAlign.Center
                                )
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = "Tap Continue to open Google's activation page and enter this code:",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center
                                )
                                Spacer(Modifier.height(20.dp))

                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 18.dp, vertical = 16.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            text = signInState.userCode,
                                            style = MaterialTheme.typography.headlineMedium.copy(
                                                letterSpacing = 3.sp,
                                                fontWeight = FontWeight.Bold
                                            ),
                                            color = MaterialTheme.colorScheme.onSurface,
                                            modifier = Modifier.testTag("mobile_signin_code_text")
                                        )
                                        IconButton(
                                            onClick = { onCopyCode(signInState.userCode) },
                                            modifier = Modifier.testTag("mobile_signin_copy_button")
                                        ) {
                                            Icon(
                                                Icons.Outlined.ContentCopy,
                                                contentDescription = "Copy authorization code"
                                            )
                                        }
                                    }
                                }

                                Spacer(Modifier.height(12.dp))
                                Text(
                                    text = "Activation page: ${signInState.verificationUrl}",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary,
                                    textAlign = TextAlign.Center
                                )
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    text = "Expires in ${signInState.remainingSeconds / 60}m ${signInState.remainingSeconds % 60}s • Waiting for approval...",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center
                                )

                                Spacer(Modifier.height(22.dp))
                                Button(
                                    onClick = {
                                        onContinue(signInState.userCode, signInState.verificationUrl)
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(50.dp)
                                        .testTag("mobile_signin_continue_button")
                                ) {
                                    Icon(
                                        Icons.Outlined.OpenInBrowser,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text("Continue")
                                }
                                Spacer(Modifier.height(10.dp))
                                OutlinedButton(
                                    onClick = onCancel,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                        .testTag("mobile_signin_cancel_button")
                                ) {
                                    Text("Cancel")
                                }
                            }

                            is SignInFlowState.Success -> {
                                Surface(
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    modifier = Modifier.size(56.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            Icons.Outlined.CheckCircle,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(32.dp)
                                        )
                                    }
                                }
                                Spacer(Modifier.height(14.dp))
                                Text(
                                    text = "Signed in as ${signInState.account.channelName}",
                                    style = MaterialTheme.typography.titleMedium,
                                    textAlign = TextAlign.Center
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = "Returning to SUII TUBE...",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            is SignInFlowState.Error -> {
                                Icon(
                                    Icons.Outlined.ErrorOutline,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(40.dp)
                                )
                                Spacer(Modifier.height(12.dp))
                                Text(
                                    text = "Authorization Not Completed",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.error
                                )
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    text = signInState.message,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center
                                )
                                Spacer(Modifier.height(18.dp))
                                Button(
                                    onClick = onRetry,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("mobile_signin_retry_button")
                                ) {
                                    Text("Try Again")
                                }
                                Spacer(Modifier.height(8.dp))
                                TextButton(onClick = { showCustomOAuthDialog = true }) {
                                    Icon(Icons.Outlined.Key, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Advanced: Use Custom OAuth Client")
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCustomOAuthDialog) {
        var clientId by remember { mutableStateOf("") }
        var clientSecret by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showCustomOAuthDialog = false },
            title = { Text("Custom OAuth Client (Optional)") },
            text = {
                Column {
                    Text(
                        text = "Only needed if automatic YouTube TV client discovery is blocked on your network. Enter a Google Cloud TV/Limited-Input Client ID and Secret.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = clientId,
                        onValueChange = { clientId = it },
                        label = { Text("Client ID") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = clientSecret,
                        onValueChange = { clientSecret = it },
                        label = { Text("Client Secret") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = clientId.isNotBlank() && clientSecret.isNotBlank(),
                    onClick = {
                        showCustomOAuthDialog = false
                        onSaveCustomOAuth(clientId, clientSecret)
                    }
                ) { Text("Save & Retry") }
            },
            dismissButton = {
                TextButton(onClick = { showCustomOAuthDialog = false }) { Text("Cancel") }
            }
        )
    }
}
