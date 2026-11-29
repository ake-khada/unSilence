package com.unsilence.app.data.storage

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.system.Os
import android.system.OsConstants
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private class RecordKeys(private val filename: String) {
    private val keystore by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }
    private fun alias(slot: Int) = "com.unsilence.$filename.$slot"
    fun get(slot: Int, allowCreation: Boolean): SecretKey {
        val name = alias(slot)
        val existing = keystore.getKey(name, null)
        if (existing is SecretKey) return existing
        if (!allowCreation || existing != null) throw GeneralSecurityException("Stored encryption key unavailable")
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(name, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }
}

/** Authenticated records in noBackupFilesDir. The caller serializes reads and writes. */
internal class KeystoreRecordFile(
    private val file: File,
    private val sync: (File) -> Unit = ::syncRecordDirectory,
    private val key: (Int, Boolean) -> SecretKey = RecordKeys(file.name)::get,
) {
    private fun cipher(slot: Int, mode: Int, iv: ByteArray? = null, create: Boolean = false): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            if (iv == null) init(mode, key(slot, create)) else init(mode, key(slot, create), GCMParameterSpec(128, iv))
            updateAAD(file.name.toByteArray(Charsets.UTF_8))
            updateAAD(byteArrayOf(VERSION, slot.toByte()))
        }

    /** Only an absent file represents a new installation. */
    fun readEnvelope(): ByteArray? = try {
        Files.newInputStream(file.toPath()).use { input ->
            val size = Files.size(file.toPath())
            if (size > Int.MAX_VALUE.toLong()) throw IOException("Invalid encrypted record length")
            ByteArray(size.toInt()).also { DataInputStream(input).readFully(it) }
        }
    } catch (_: NoSuchFileException) {
        null
    }

    fun decrypt(envelope: ByteArray): ByteArray {
        if (envelope.size < 30 || envelope[0] != VERSION || envelope[1].toInt() !in 0..1)
            throw IOException("Unsupported encrypted record")
        val cipher = cipher(envelope[1].toInt(), Cipher.DECRYPT_MODE, envelope.copyOfRange(2, 14))
        return cipher.doFinal(envelope, 14, envelope.size - 14)
    }

    /** Recovery writes with an alternate alias, leaving the previous key usable until replacement succeeds. */
    fun write(data: ByteArray, previous: ByteArray?, replacingUnreadable: Boolean = false): ByteArray {
        val previousSlot = previous?.getOrNull(1)?.toInt()?.takeIf { it in 0..1 } ?: 0
        val slot = if (replacingUnreadable) 1 - previousSlot else previousSlot
        val cipher = cipher(slot, Cipher.ENCRYPT_MODE, create = previous == null || replacingUnreadable)
        check(cipher.iv.size == 12)
        val bytes = byteArrayOf(VERSION, slot.toByte()) + cipher.iv + cipher.doFinal(data)
        val temp = File(file.parentFile, "${file.name}.new")
        try {
            stage(temp, bytes)
            val verified = decrypt(temp.readBytes())
            try {
                if (!verified.contentEquals(data)) throw IOException("Encrypted record verification failed")
            } finally {
                verified.fill(0)
            }
            Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            try {
                syncDirectory()
            } catch (failure: Exception) {
                // A failed directory sync follows the rename. Restore the last acknowledged file.
                if (previous == null) Files.delete(file.toPath()) else {
                    stage(temp, previous)
                    Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                }
                syncDirectory()
                throw failure
            }
        } finally {
            temp.delete()
        }
        return bytes
    }

    private fun stage(temp: File, bytes: ByteArray) {
        temp.outputStream().use {
            it.write(bytes)
            it.fd.sync()
        }
    }

    fun syncDirectory() = sync(requireNotNull(file.parentFile))

    private companion object {
        const val VERSION: Byte = 1
    }
}

private fun syncRecordDirectory(directory: File) {
    val descriptor = Os.open(directory.path, OsConstants.O_RDONLY, 0)
    try { Os.fsync(descriptor) } finally { Os.close(descriptor) }
}
