package com.unsilence.app.data.auth

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultLauncher
import com.vitorpamplona.quartz.nip55AndroidSigner.api.CommandType
import com.vitorpamplona.quartz.nip55AndroidSigner.api.SignerResult
import com.vitorpamplona.quartz.nip55AndroidSigner.api.permission.Permission
import com.vitorpamplona.quartz.nip55AndroidSigner.client.ExternalSignerLogin

/** The regular and in-place offline releases share an ID. The separate Offline edition has its own. */
enum class AmberSigner(val packageName: String, val label: String) {
    Standard("com.greenart7c3.nostrsigner", "Amber"),
    Offline("com.greenart7c3.nostrsigner.offline", "Amber Offline");

    fun isInstalled(context: Context): Boolean =
        createLoginIntent().resolveActivity(context.packageManager)?.packageName == packageName

    fun createLoginIntent(currentUser: String? = null): Intent =
        ExternalSignerLogin.createIntent(FULL_PERMISSIONS, packageName).apply {
            if (currentUser != null) putExtra("current_user", currentUser)
        }

    // The selected app can disappear or be disabled between discovery and the tap.
    fun launch(launcher: ActivityResultLauncher<Intent>, currentUser: String? = null): Boolean = try {
        launcher.launch(createLoginIntent(currentUser))
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

    /** The response can confirm the requested signer, never choose a different one. */
    fun parseLoginResult(result: ActivityResult): String? {
        if (result.resultCode != Activity.RESULT_OK) return null
        val data = result.data ?: return null
        if (data.hasExtra("rejected")) return null
        val reply = ExternalSignerLogin.parseResult(data) as? SignerResult.RequestAddressed.Successful
            ?: return null
        if (reply.result.packageName != packageName) return null
        return normalizeAmberPubkey(reply.result.pubkey)
    }
}

/**
 * Full set of permissions unSilence needs over its lifetime. Requested at login
 * so Amber shows them all on its consent screen — one tap grants everything.
 * Without this, individual operations silently fail when Amber's content provider
 * returns "no permission" and Quartz skips the activity-intent fallback on
 * permanent rejections (per NIP-55 spec).
 */
private val FULL_PERMISSIONS: List<Permission> = listOf(
    Permission(CommandType.SIGN_EVENT),
    Permission(CommandType.SIGN_EVENT, 13),
    Permission(CommandType.SIGN_EVENT, 22242),
    Permission(CommandType.NIP44_ENCRYPT),
    Permission(CommandType.NIP44_DECRYPT),
    Permission(CommandType.NIP04_ENCRYPT),
    Permission(CommandType.NIP04_DECRYPT),
    Permission(CommandType.DECRYPT_ZAP_EVENT),
)
