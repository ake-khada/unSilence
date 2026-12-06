package com.unsilence.app.ui.onboarding

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import com.unsilence.app.ui.common.LocalShowSnackbar
import androidx.hilt.navigation.compose.hiltViewModel
import com.unsilence.app.ui.common.ActivityNotice
import com.unsilence.app.ui.common.AppFeedback
import com.unsilence.app.ui.common.LoadingScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import com.unsilence.app.ui.navigation.AppNavigation

@Composable
internal fun RootScreen(
    activityNotices: Flow<ActivityNotice>,
    viewModel: RootViewModel = hiltViewModel(),
    onMediaBackdropChange: (Boolean) -> Unit = {},
) {
    if (viewModel.opening) {
        LoadingScreen()
        return
    }
    val pubkey = if (viewModel.isLoggedIn && !viewModel.isLoggingOut) viewModel.keyManager.getPublicKeyHex().orEmpty() else ""
    val sessionKey = if (viewModel.isLoggedIn && !viewModel.isLoggingOut) {
        "$pubkey-${viewModel.sessionId}"
    } else null
    SessionContent(sessionKey) {
        AppFeedback(pubkey, activityNotices) {
            val notice = LocalShowSnackbar.current
            LaunchedEffect(viewModel.logoutError) {
                viewModel.logoutError?.let { message ->
                    notice(message)
                    viewModel.acknowledgeLogoutFailure()
                }
            }
            if (viewModel.isLoggingOut) {
                LoadingScreen()
            } else if (viewModel.isLoggedIn) {
                AppNavigation(
                    routes = viewModel.routes,
                    ownPubkey = pubkey,
                    sessionKey = requireNotNull(sessionKey),
                    onLogout = viewModel::logout,
                    textSize = viewModel.textSize,
                    onMediaBackdropChange = onMediaBackdropChange,
                    theme = viewModel.theme,
                    onThemeChange = { theme ->
                        viewModel.setTheme(theme) { notice("Couldn’t save theme. Try again.") }
                    },
                    onTextSizeChange = { size ->
                        viewModel.setTextSize(size) { notice("Couldn’t save interface size. Try again.") }
                    },
                )
            } else {
                // A configuration change can cancel the old screen after its disk write has completed.
                LaunchedEffect(viewModel) {
                    if (withContext(Dispatchers.IO) { viewModel.keyManager.hasKey() }) viewModel.onOnboardingComplete()
                }
                OnboardingScreen(
                    routes = viewModel.routes,
                    keyManager = viewModel.keyManager,
                    unreadable = viewModel.readError,
                    retryRead = viewModel::retryOpen,
                    onComplete = viewModel::onOnboardingComplete,
                )
            }
        }
    }
}
