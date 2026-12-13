package com.unsilence.app.ui.onboarding

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.unsilence.app.data.network.transport.NetworkRouteOwner
import com.unsilence.app.data.AppBootstrapper
import com.unsilence.app.data.auth.KeyManager
import com.unsilence.app.data.blossom.BlossomServersStore
import com.unsilence.app.data.init.InitGate
import com.unsilence.app.data.relay.RelayPreferencesStore
import com.unsilence.app.domain.model.AppTextSize
import com.unsilence.app.ui.navigation.DeepLinkRouter
import com.unsilence.app.ui.settings.DevicePreference
import com.unsilence.app.domain.model.AppTheme
import com.unsilence.app.data.settings.SettingsStore
import com.unsilence.app.data.wallet.NwcManager
import com.unsilence.app.data.wallet.ZapPreferencesStore
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import javax.inject.Inject

@HiltViewModel
class RootViewModel @Inject internal constructor(
    private val savedStateHandle: SavedStateHandle,
    val keyManager: KeyManager,
    private val wallet: NwcManager,
    internal val routes: NetworkRouteOwner,
    private val bootstrapper: AppBootstrapper,
    private val initGate: InitGate,
    private val zapPreferencesStore: ZapPreferencesStore,
    private val blossomServersStore: BlossomServersStore,
    private val settingsStore: SettingsStore,
    private val preferences: RelayPreferencesStore,
    private val deepLinks: DeepLinkRouter,
) : ViewModel() {

    var isLoggedIn by mutableStateOf(false)
        private set

    var isLoggingOut by mutableStateOf(false)
        private set

    /** Incremented on each login — ensures hiltViewModel(key) creates fresh VMs
     *  even when the same pubkey re-logs in. */
    var sessionId by mutableIntStateOf(savedStateHandle[SESSION_ID_KEY] ?: 0)
        private set

    var opening by mutableStateOf(true)
        private set
    var readError by mutableStateOf(false)
        private set
    var logoutError by mutableStateOf<String?>(null)
        private set

    private var sizePreference by mutableStateOf<DevicePreference<AppTextSize>?>(null)
    val textSize: AppTextSize get() = sizePreference?.selected ?: AppTextSize.Default

    private var themePreference by mutableStateOf<DevicePreference<AppTheme>?>(null)
    val theme: AppTheme get() = themePreference?.selected ?: AppTheme.Dark

    private val initialAppearance = viewModelScope.async {
        val stored = try {
            preferences.readTextSize()
        } catch (_: IOException) {
            AppTextSize.Default
        }
        sizePreference = DevicePreference(stored, viewModelScope, preferences::setTextSize)
        val theme = try {
            withContext(Dispatchers.IO) { preferences.readTheme() }
        } catch (_: IOException) {
            AppTheme.Dark
        }
        themePreference = DevicePreference(theme, viewModelScope, preferences::setTheme)
    }

    init { openIdentity(newLogin = false) }

    fun setTheme(theme: AppTheme, onFailure: () -> Unit) {
        themePreference?.select(theme, onFailure)
    }

    fun setTextSize(size: AppTextSize, onFailure: () -> Unit) {
        sizePreference?.select(size, onFailure)
    }

    fun retryOpen() { if (!opening) openIdentity(newLogin = false) }
    fun onOnboardingComplete() { if (!isLoggedIn && !isLoggingOut && !opening) openIdentity(newLogin = true) }

    private fun openIdentity(newLogin: Boolean) {
        opening = true
        viewModelScope.launch {
            val readable = withContext(Dispatchers.IO) {
                if (newLogin) !keyManager.isStorageUnreadable() else keyManager.retryRead()
            }
            readError = !readable
            val pubkey = if (readable) keyManager.getPublicKeyHex() else null
            if (pubkey != null) {
                routes.awaitPolicy()
                routes.selectAccount(pubkey)
                withContext(Dispatchers.IO) { wallet.resetIfOwnerChanged(pubkey) }
                selectPreferenceOwner(pubkey)
                val initSession = initGate.beginSession(pubkey)
                if (newLogin) {
                    sessionId++
                    savedStateHandle[SESSION_ID_KEY] = sessionId
                }
                isLoggedIn = true
                viewModelScope.launch(Dispatchers.IO) { bootstrapper.bootstrap(pubkey, initSession) }
            }
            initialAppearance.await()
            opening = false
        }
    }

    fun logout() {
        if (isLoggingOut) return
        deepLinks.clear()
        isLoggingOut = true
        viewModelScope.launch {
            // Hide account navigation while storage is cleared. If a write fails, keep the
            // identity available and reselect its wallet before presenting the session again.
            try {
                logoutError = withContext(Dispatchers.IO) {
                    val owner = keyManager.getPublicKeyHex()
                    when {
                        !wallet.clear(owner, signingOut = true) -> "Couldn’t clear the saved wallet. Check Zap settings and try signing out again."
                        keyManager.clear() -> null
                        else -> {
                            if (owner != null) wallet.resetIfOwnerChanged(owner)
                            "The wallet was cleared. Your account is still signed in. Try signing out again."
                        }
                    }
                }
                if (logoutError != null) return@launch
                isLoggedIn = false
                routes.selectAccount(null)
                withContext(Dispatchers.IO) {
                    bootstrapper.teardown()
                }
            } finally {
                isLoggingOut = false
            }
        }
    }

    fun acknowledgeLogoutFailure() { logoutError = null }

    private fun selectPreferenceOwner(pubkey: String) {
        zapPreferencesStore.selectOwner(pubkey)
        blossomServersStore.selectOwner(pubkey)
        settingsStore.selectOwner(pubkey)
    }

    private companion object {
        const val SESSION_ID_KEY = "root_session_id"
    }
}
