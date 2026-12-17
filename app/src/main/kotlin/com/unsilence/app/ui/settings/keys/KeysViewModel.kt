package com.unsilence.app.ui.settings.keys

import android.content.Context
import androidx.lifecycle.ViewModel
import com.unsilence.app.data.auth.AmberSigner
import com.unsilence.app.data.auth.KeyManager
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip19Bech32.toNpub
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject

data class KeysUiState(
    val amberSigner: AmberSigner? = null,
    val amberInstalled: Boolean = false,
    val publicKeyHex: String? = null,
    val publicNpub: String? = null,
)

@HiltViewModel
class KeysViewModel @Inject constructor(
    private val keyManager: KeyManager,
    @ApplicationContext private val context: Context,
) : ViewModel() {
    private val _uiState = MutableStateFlow(buildState())
    val uiState: StateFlow<KeysUiState> = _uiState.asStateFlow()

    fun refreshAmberInstallState() {
        _uiState.update { it.copy(amberInstalled = it.amberSigner?.isInstalled(context) == true) }
    }

    suspend fun privateKeyHexForReveal(): String? = withContext(Dispatchers.IO) {
        keyManager.getPrivateKeyHex(uiState.value.publicKeyHex)
    }

    private fun buildState(): KeysUiState {
        val pubHex = keyManager.getPublicKeyHex()
        val amber = keyManager.amberSigner
        return KeysUiState(
            amberSigner = amber,
            amberInstalled = amber?.isInstalled(context) == true,
            publicKeyHex = pubHex,
            publicNpub = pubHex?.hexToByteArray()?.toNpub(),
        )
    }
}
