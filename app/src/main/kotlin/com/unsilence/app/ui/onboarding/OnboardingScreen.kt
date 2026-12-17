package com.unsilence.app.ui.onboarding

import com.unsilence.app.data.network.transport.NetworkRouteOwner
import com.unsilence.app.ui.settings.SignInConnection
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import com.unsilence.app.ui.theme.TextPrimary
import com.unsilence.app.ui.theme.OnAccent
import com.unsilence.app.ui.theme.Background
import com.unsilence.app.ui.theme.appSp

import com.unsilence.app.ui.theme.AppTextStyles
import com.unsilence.app.ui.common.LocalShowSnackbar
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Key
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.unsilence.app.data.auth.AmberSigner
import com.unsilence.app.data.auth.KeyManager
import com.unsilence.app.ui.common.LogoMark
import com.unsilence.app.ui.common.rememberAnimatorDurationScale
import com.unsilence.app.ui.theme.BorderDefault
import com.unsilence.app.ui.theme.Brand
import com.unsilence.app.ui.theme.Spacing
import com.unsilence.app.ui.theme.Text3
import com.unsilence.app.ui.theme.TextSecondary

private val ButtonShape  = RoundedCornerShape(16.dp)

private val ButtonPadding = PaddingValues(horizontal = 24.dp, vertical = 16.dp)

@Composable
internal fun OnboardingScreen(keyManager: KeyManager, routes: NetworkRouteOwner, unreadable: Boolean = false, retryRead: () -> Unit = {}, onComplete: () -> Unit) {
    val showNotice = LocalShowSnackbar.current
    val uriHandler = LocalUriHandler.current
    val clipboardManager = LocalClipboardManager.current

    var showImportField by remember { mutableStateOf(false) }
    var importText      by remember { mutableStateOf("") }
    var importError     by remember { mutableStateOf<String?>(null) }

    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    fun save(action: () -> Boolean, onFailure: () -> Unit, success: () -> Unit = {}) {
        if (saving) return
        saving = true
        scope.launch {
            try {
                if (withContext(Dispatchers.IO) { action() }) {
                    success()
                    onComplete()
                } else onFailure()
            } finally { saving = false }
        }
    }

    val context = LocalContext.current
    var amberChoices by remember { mutableStateOf(emptyList<AmberSigner>()) }
    var requestedAmber by rememberSaveable { mutableStateOf<AmberSigner?>(null) }
    val amberLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val signer = requestedAmber
        requestedAmber = null
        val pubkey = signer?.parseLoginResult(result)
        if (signer != null && pubkey != null) {
            save({ keyManager.signInWithAmber(pubkey, signer, unreadable) },
                { showNotice("Couldn’t save Amber sign-in. Try again.") })
        } else showNotice("Amber sign-in failed or was cancelled")
    }

    fun signIn(signer: AmberSigner) {
        amberChoices = emptyList()
        requestedAmber = signer
        if (!signer.launch(amberLauncher)) {
            requestedAmber = null
            showNotice("Couldn’t open ${signer.label}.")
        }
    }

    if (amberChoices.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { amberChoices = emptyList() },
            title = { Text("Choose your signer") },
            text = {
                Column {
                    amberChoices.forEach { signer ->
                        TextButton(onClick = { signIn(signer) }, modifier = Modifier.fillMaxWidth()) {
                            Text(signer.label)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { amberChoices = emptyList() }) { Text("Cancel") } },
        )
    }

    val compact = LocalWindowInfo.current.containerSize.height < with(LocalDensity.current) { 740.dp.roundToPx() }
    OnboardingLayout {
        // 1. Status bar inset
        Spacer(Modifier.statusBarsPadding())

        // 2. Top weighted spacer (golden ratio: 1.618 above, 1.0 below)
        Spacer(Modifier.weight(1.618f))

        // 3. Animated waveform mark
        LogoMark(
            sizeDp = if (compact) 64.dp else 112.dp,
            color = Brand,
            static = rememberAnimatorDurationScale() == 0f,
        )

        // 4. Logo → headline
        Spacer(Modifier.height(if (compact) Spacing.medium else Spacing.xxl))

        // 5. Headline
        Text(
            text = buildAnnotatedString {
                withStyle(SpanStyle(color = TextPrimary)) {
                    append("Find your\npeople. Speak\n")
                }
                withStyle(SpanStyle(color = Brand)) {
                    append("freely.")
                }
            },
            fontSize      = if (compact) 36.appSp else 44.appSp,
            fontWeight    = FontWeight.Bold,
            lineHeight    = if (compact) 40.appSp else 48.appSp,
            letterSpacing = (-0.9).appSp,
        )

        // 6. Headline → subtitle
        Spacer(Modifier.height(Spacing.large))

        // 7. Subtitle
        Text(
            text       = "unSilence is a Nostr client. Your identity lives on a key, not a server \u2014 and goes with you everywhere.",
            color      = TextSecondary,
            style = AppTextStyles.bodyLarge,
            lineHeight = 21.appSp,
            modifier   = Modifier.widthIn(max = 320.dp),
        )

        // 8. Subtitle → buttons
        Spacer(Modifier.height(if (compact) Spacing.medium else Spacing.xxl))

        SignInConnection(routes)
        Spacer(Modifier.height(Spacing.small))

        if (unreadable) {
            Text("The saved account could not be read. Try again, or restore your account with its backup key or Amber. Restoring replaces the saved account on this device.",
                color = TextSecondary, style = AppTextStyles.body)
            TextButton(onClick = retryRead, enabled = !saving) { Text("Try again", color = Brand) }
        }
        // 9. PRIMARY — Create new identity
        Button(
            onClick = {
                save({ keyManager.generateNewKey() != null }, { showNotice("Couldn’t save the new identity. Try again.") })
            },
            enabled = !saving && !unreadable,
            shape          = ButtonShape,
            contentPadding = ButtonPadding,
            colors         = ButtonDefaults.buttonColors(
                containerColor = Brand,
                contentColor   = OnAccent,
            ),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Create new identity", style = AppTextStyles.bodyLarge, fontWeight = FontWeight.SemiBold)
        }

        // 10.
        Spacer(Modifier.height(Spacing.small))

        // 11. SECONDARY — I already have keys
        OutlinedButton(
            onClick        = { showImportField = !showImportField; importError = null },
            shape          = ButtonShape,
            border         = BorderStroke(1.dp, BorderDefault),
            contentPadding = ButtonPadding,
            colors         = ButtonDefaults.outlinedButtonColors(contentColor = TextPrimary),
            modifier       = Modifier.fillMaxWidth(),
        ) {
            Text("I already have keys", style = AppTextStyles.bodyLarge)
        }

        // Import key expansion
        if (showImportField) {
            Spacer(Modifier.height(Spacing.small))

            if (importText.isBlank()) {
                // Paste from clipboard button
                OutlinedButton(
                    onClick = {
                        val clip = clipboardManager.getText()?.text?.trim().orEmpty()
                        if (clip.isNotBlank()) {
                            importText = clip
                            importError = null
                        } else {
                            importError = "Clipboard is empty \u2014 copy your nsec1\u2026 key first"
                        }
                    },
                    shape          = ButtonShape,
                    border         = BorderStroke(1.dp, BorderDefault),
                    contentPadding = ButtonPadding,
                    colors         = ButtonDefaults.outlinedButtonColors(contentColor = TextSecondary),
                    modifier       = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        imageVector        = Icons.Filled.ContentPaste,
                        contentDescription = null,
                        modifier           = Modifier.padding(end = Spacing.small).size(16.dp),
                    )
                    Text("Paste from clipboard", style = AppTextStyles.body)
                }
            } else {
                // Confirm the paste without exposing key material.
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, TextSecondary, ButtonShape)
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalAlignment     = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text       = "Key pasted \u2014 tap to import",
                        color      = TextPrimary,
                        style = AppTextStyles.body,
                        maxLines   = 1,
                        modifier   = Modifier.weight(1f).padding(end = Spacing.small),
                        overflow   = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                    IconButton(onClick = {
                        val input = importText
                        save({ keyManager.importKey(input, unreadable) }, onFailure = {
                            importText = ""
                            importError = "Invalid key or unable to save. Paste an nsec or 64-character hex key and retry."
                        }) {
                            try {
                                if (clipboardManager.getText()?.text?.trim() == input) clipboardManager.setText(AnnotatedString(""))
                            } catch (_: SecurityException) { /* The system can revoke clipboard access when backgrounded. */ }
                            importText = ""
                        }
                    }) {
                        Icon(
                            imageVector        = Icons.AutoMirrored.Filled.Send,
                            contentDescription = "Submit key",
                            tint               = Brand.copy(alpha = 0.55f),
                            modifier           = Modifier.size(20.dp),
                        )
                    }
                }
            }

            // Error message
            if (importError != null) {
                Text(
                    text     = importError!!,
                    color    = com.unsilence.app.ui.theme.Error,
                    style = AppTextStyles.caption,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(top = Spacing.micro),
                )
            }
        }

        // 12.
        Spacer(Modifier.height(Spacing.small))

        // 13. TERTIARY — Sign in with Amber
        TextButton(
            enabled = !saving && requestedAmber == null,
            onClick = {
                val installed = AmberSigner.entries.filter { it.isInstalled(context) }
                when (installed.size) {
                    0 -> showNotice("Amber app not installed")
                    1 -> signIn(installed.single())
                    else -> amberChoices = installed
                }
            },
            colors   = ButtonDefaults.textButtonColors(contentColor = TextSecondary),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(
                imageVector        = Icons.Filled.Key,
                contentDescription = null,
                modifier           = Modifier.padding(end = Spacing.medium).size(16.dp),
            )
            Text("Sign in with Amber", style = AppTextStyles.body)
        }

        // 14. Buttons → footer
        Spacer(Modifier.height(Spacing.xl))

        // 15. Footer block, centered
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier            = Modifier.fillMaxWidth(),
        ) {
            Text(
                text          = "YOUR KEYS  \u00B7  YOUR VOICE  \u00B7  NO RECOVERY",
                color         = Text3,
                style = AppTextStyles.footnote,
                letterSpacing = 1.5.appSp,
            )
            TextButton(
                onClick = { uriHandler.openUri("https://nostr.com") },
                colors  = ButtonDefaults.textButtonColors(contentColor = TextSecondary),
            ) {
                Text("What is Nostr? \u2197", style = AppTextStyles.bodyLarge)
            }
        }

        // 16. Bottom weighted spacer
        Spacer(Modifier.weight(1f))

        // 17. System navigation inset
        Spacer(Modifier.navigationBarsPadding())
    }
}

@Composable
private fun OnboardingLayout(content: @Composable ColumnScope.() -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize().background(Background).imePadding()) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .heightIn(min = maxHeight).padding(horizontal = 28.dp),
            content = content,
        )
    }
}
