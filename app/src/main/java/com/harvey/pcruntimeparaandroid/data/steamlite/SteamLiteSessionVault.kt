package com.harvey.pcruntimeparaandroid.data.steamlite

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Opt-in, app-private storage for an official Steam refresh token obtained
 * through user-approved Steam Guard QR login.
 *
 * Format: MAGIC(4) + IV(12) + AES/GCM ciphertext and tag.
 * AES key stays non-exportable in AndroidKeyStore. The encrypted record lives
 * exclusively in noBackupFilesDir. Do not log its arguments or return them
 * to Compose or telemetry.
 *
 * This is called only by the native JNI bridge, not by UI code.
 */
internal class SteamLiteSessionVault(context: Context) {
    private val record = AtomicFile(context.applicationContext.noBackupFilesDir.resolve("steam_lite_session.bin"))

    @Synchronized
    fun hasSaved(): Boolean = record.baseFile.isFile

    @Synchronized
    fun save(account: String, token: String): Boolean {
        if (account.isBlank() || account.length > 128 ||
            token.isBlank() || token.length > 8192 ||
            account.contains('\n') || token.contains('\n')
        ) return false
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val iv = cipher.iv
            require(iv.size == 12)
            val bytes = (account + "\n" + token).toByteArray(StandardCharsets.UTF_8)
            val encrypted = try {
                cipher.doFinal(bytes)
            } finally {
                bytes.fill(0)
            }
            val recordBytes = ByteArrayOutputStream().apply {
                write(MAGIC)
                write(iv)
                write(encrypted)
            }.toByteArray()
            val stream = record.startWrite()
            try {
                stream.write(recordBytes)
                record.finishWrite(stream)
            } catch (error: Exception) {
                record.failWrite(stream)
                throw error
            }
            true
        }.getOrDefault(false)
    }

    /** Only the JNI native bridge may consume these credentials. */
    @Synchronized
    fun restore(): Array<String>? = runCatching {
        require(record.baseFile.length() in 33L..16384L)
        val raw = record.openRead().use { input ->
            // Prevent malformed/untrusted ciphertext from allocating huge buffers.
            val bytes = input.readBytes()
            require(bytes.size in 33..16384)
            bytes
        }
        require(raw.copyOfRange(0, MAGIC.size).contentEquals(MAGIC))
        val iv = raw.copyOfRange(MAGIC.size, MAGIC.size + 12)
        val encrypted = raw.copyOfRange(MAGIC.size + 12, raw.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        val plain = cipher.doFinal(encrypted)
        val decoded = try {
            String(plain, StandardCharsets.UTF_8)
        } finally {
            plain.fill(0)
        }
        val boundary = decoded.indexOf('\n')
        require(boundary in 1 until decoded.lastIndex)
        val account = decoded.substring(0, boundary)
        val token = decoded.substring(boundary + 1)
        require(account.length <= 128 && token.length <= 8192)
        arrayOf(account, token)
    }.getOrNull()

    /** Discards the local credential and its encryption key. */
    @Synchronized
    fun clear(): Boolean = runCatching {
        record.delete()
        val keystore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (keystore.containsAlias(KEY_ALIAS)) keystore.deleteEntry(KEY_ALIAS)
        !record.baseFile.exists()
    }.getOrDefault(false)

    private fun key(): SecretKey {
        val keystore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = keystore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setKeySize(256)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .setUserAuthenticationRequired(false)
                .build()
        )
        return generator.generateKey()
    }

    private companion object {
        const val KEY_ALIAS = "androidpc.steam_lite.session.v1"
        val MAGIC = byteArrayOf(0x53, 0x4C, 0x53, 0x01)
    }
}
