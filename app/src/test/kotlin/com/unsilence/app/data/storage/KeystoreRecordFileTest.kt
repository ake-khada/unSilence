package com.unsilence.app.data.storage

import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import javax.crypto.AEADBadTagException
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class KeystoreRecordFileTest {
    @get:Rule val directory = TemporaryFolder()
    private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
    private val payload = "example".encodeToByteArray()
    private fun store(name: String) = KeystoreRecordFile(File(directory.root, name), sync = {}) { _, _ -> key }

    @Test fun envelopeUsesRandomNoncesAndAuthenticatesPayloadAndName() {
        val first = store("identity")
        val a = first.write(payload, null)
        val b = first.write(payload, a)
        assertFalse(a.contentEquals(b))
        assertArrayEquals(payload, first.decrypt(b))
        assertThrows(AEADBadTagException::class.java) { store("wallet").decrypt(b) }
        b[b.lastIndex] = (b.last().toInt() xor 1).toByte()
        assertThrows(AEADBadTagException::class.java) { first.decrypt(b) }
    }

    @Test fun unsupportedVersionSlotAndTruncationFailClosed() {
        val record = store("journal")
        val valid = record.write(payload, null)
        for (index in 0..1) {
            val unsupported = valid.copyOf().also { it[index] = 42 }
            assertThrows(IOException::class.java) { record.decrypt(unsupported) }
        }
        assertThrows(IOException::class.java) { record.decrypt(valid.copyOf(12)) }
        val otherSlot = valid.copyOf().also { it[1] = 1 }
        assertThrows(AEADBadTagException::class.java) { record.decrypt(otherSlot) }
    }

    @Test fun directorySyncFailureRestoresTheAcknowledgedRecordOrSignedOutState() {
        val file = File(directory.root, "identity")
        var failNextSync = true
        val record = KeystoreRecordFile(file, sync = {
            if (failNextSync) {
                failNextSync = false
                throw IOException("test directory unavailable")
            }
        }) { _, _ -> key }
        assertThrows(IOException::class.java) { record.write(payload, null) }
        assertFalse(file.exists())
        val before = record.write(payload, null)
        failNextSync = true
        assertThrows(IOException::class.java) { record.write(byteArrayOf(4), before) }
        assertArrayEquals(before, file.readBytes())
    }

    @Test fun readbackFailureDoesNotReplaceEarlierRecordOrLeaveTemporaryFile() {
        val file = File(directory.root, "test")
        val record = store(file.name)
        val original = record.write(payload, null)
        var lookups = 0
        val failing = KeystoreRecordFile(file, sync = {}) { _, create ->
            assertFalse(create)
            if (++lookups == 2) throw GeneralSecurityException("fixture unavailable")
            key
        }
        assertThrows(GeneralSecurityException::class.java) { failing.write(byteArrayOf(3), original) }
        assertArrayEquals(original, file.readBytes())
        assertArrayEquals(payload, record.decrypt(file.readBytes()))
        assertEquals(listOf("test"), directory.root.list()?.toList())
    }
}
