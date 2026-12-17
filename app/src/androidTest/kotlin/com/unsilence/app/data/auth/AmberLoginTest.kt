package com.unsilence.app.data.auth

import android.app.Activity
import android.content.Intent
import androidx.activity.result.ActivityResult
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AmberLoginTest {
    private val publicKey = "a5".repeat(32)

    private fun reply(signer: AmberSigner = AmberSigner.Standard) = Intent().putExtra("result", publicKey)
        .putExtra("package", signer.packageName)

    @Test fun loginOpensAmberWithTheSamePermissionsAsReauthorization() {
        assertEquals("com.greenart7c3.nostrsigner", AmberSigner.Standard.packageName)
        assertEquals("com.greenart7c3.nostrsigner.offline", AmberSigner.Offline.packageName)
        for (signer in AmberSigner.entries) {
            val login = signer.createLoginIntent()
            val reauthorize = signer.createLoginIntent(publicKey)
            assertEquals(signer.packageName, login.`package`)
            assertEquals(signer.packageName, reauthorize.`package`)
            assertTrue(!login.getStringExtra("permissions").isNullOrBlank())
            assertEquals(reauthorize.getStringExtra("permissions"), login.getStringExtra("permissions"))
            assertNull(login.getStringExtra("current_user"))
            assertEquals(publicKey, reauthorize.getStringExtra("current_user"))
        }
    }

    @Test fun successfulAmberReplyReturnsThePublicKey() {
        for (signer in AmberSigner.entries) {
            val result = ActivityResult(Activity.RESULT_OK, reply(signer))
            assertEquals(publicKey, signer.parseLoginResult(result))
        }
    }

    @Test fun responseCannotSelectAnotherPackage() {
        for (signer in AmberSigner.entries) {
            val other = AmberSigner.entries.single { it != signer }
            for (intent in listOf(reply(other), reply().putExtra("package", "other.signer"),
                reply().apply { removeExtra("package") })) {
                assertNull(signer.parseLoginResult(ActivityResult(Activity.RESULT_OK, intent)))
            }
        }
    }

    @Test fun cancelledResultWithDataCannotCompleteLogin() {
        assertNull(AmberSigner.Standard.parseLoginResult(ActivityResult(Activity.RESULT_CANCELED, reply())))
    }

    @Test fun explicitlyRejectedReplyCannotCompleteLogin() {
        val data = reply().putExtra("rejected", true)
        assertNull(AmberSigner.Standard.parseLoginResult(ActivityResult(Activity.RESULT_OK, data)))
    }

    @Test fun malformedReplyCannotCompleteAuthorization() {
        val data = reply().putExtra("result", "invalid")
        assertNull(AmberSigner.Standard.parseLoginResult(ActivityResult(Activity.RESULT_OK, data)))
    }
}
