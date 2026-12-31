package com.heytesla.app.speech.product

import android.content.Context
import com.heytesla.app.vehicle.key.deviceEncryptionKey
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import okhttp3.Request

enum class VoiceKeyStatus { CHECKING, ABSENT, REGISTERED, UNREADABLE, SAVING }

internal class GeminiKey private constructor(private val value: String) {
    fun authorize(builder: Request.Builder): Request.Builder = builder.header("x-goog-api-key", value)
    fun bytes() = value.toByteArray(Charsets.US_ASCII)
    override fun toString() = "GeminiKey(REDACTED)"

    companion object {
        private val format = Regex("""(?:AIza[A-Za-z0-9_-]{20,256}|AQ\.[A-Za-z0-9_.-]{20,300})""")
        fun parse(input: String) = if (format.matches(input)) GeminiKey(input) else null
    }
}

internal class GeminiKeyStore(root: File, key: (Boolean) -> SecretKey, destroy: () -> Unit) :
    EncryptedVoiceKeyStore<GeminiKey>(root, key, destroy, "gemini", GeminiKey::bytes, { GeminiKey.parse(it) }) {
    constructor(context: Context) : this(context.noBackupFilesDir, { deviceEncryptionKey(ALIAS, it) }, {
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(ALIAS) }
    })

    private companion object { const val ALIAS = "hey_tesla_gemini_voice_aes_gcm_v1" }
}

internal abstract class EncryptedVoiceKeyStore<K : Any>(
    private val root: File,
    private val key: (Boolean) -> SecretKey,
    private val destroy: () -> Unit,
    provider: String,
    private val encode: (K) -> ByteArray,
    private val parse: (String) -> K?,
) {
    private val aad = "heytesla.$provider-voice.v1".toByteArray(Charsets.US_ASCII)
    private val file = File(root, "$provider-voice-v1.enc").toPath()
    private val pending = file.resolveSibling("${file.fileName}.pending")

    @Synchronized fun read(): K? {
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return null
        check(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) in 30L..541L)
        val envelope = Files.readAllBytes(file)
        check(envelope[0] == VERSION)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, envelope, 1, 12))
        cipher.updateAAD(aad)
        val plain = cipher.doFinal(envelope, 13, envelope.size - 13)
        return try { checkNotNull(parse(String(plain, Charsets.US_ASCII))) }
        finally { plain.fill(0) }
    }

    fun status(): VoiceKeyStatus = try {
        if (read() == null) VoiceKeyStatus.ABSENT else VoiceKeyStatus.REGISTERED
    } catch (_: Exception) { VoiceKeyStatus.UNREADABLE }

    @Synchronized fun update(value: K?): Boolean = try {
        if (value == null) {
            destroy()
            Files.deleteIfExists(pending)
            Files.deleteIfExists(file)
        } else {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key(true))
            cipher.updateAAD(aad)
            check(cipher.iv.size == 12)
            val plain = encode(value)
            val encrypted = try { cipher.doFinal(plain) } finally { plain.fill(0) }
            FileOutputStream(pending.toFile()).use {
                it.write(VERSION.toInt()); it.write(cipher.iv); it.write(encrypted); it.fd.sync()
            }
            Files.move(pending, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
        FileChannel.open(root.toPath(), StandardOpenOption.READ).use { it.force(true) }
        true
    } catch (_: Exception) { false }

    private companion object {
        const val VERSION: Byte = 1
    }
}
