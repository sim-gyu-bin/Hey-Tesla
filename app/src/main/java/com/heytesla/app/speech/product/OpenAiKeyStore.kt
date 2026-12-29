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

/** 원문을 화면 상태, 예외, 로그에 전달하지 않는다. */
internal class OpenAiKey private constructor(private val value: String) {
    fun authorization() = "Bearer $value"
    fun bytes() = value.toByteArray(Charsets.US_ASCII)
    override fun toString() = "OpenAiKey(REDACTED)"

    companion object {
        private val format = Regex("sk-[A-Za-z0-9_-]{30,509}")
        fun parse(input: String) = if (format.matches(input)) OpenAiKey(input) else null
    }
}

enum class OpenAiKeyStatus { CHECKING, ABSENT, REGISTERED, UNREADABLE, SAVING }

/** 예약 시점의 권한만 사용한다. 이후 저장이 끝나도 실행 중인 회차에 새 전송 권한을 주지 않는다. */
internal fun OpenAiKeyStatus.reader(store: OpenAiKeyStore?): () -> OpenAiKey? = when (this) {
    OpenAiKeyStatus.REGISTERED -> { { store?.read() } }
    OpenAiKeyStatus.UNREADABLE -> { { error("KEY_ERROR") } }
    else -> { { null } }
}

/** 단일 runtime 소유. 삭제는 전용 alias와 암호문에만 적용하며 복구용 평문/이전 키를 남기지 않는다. */
internal class OpenAiKeyStore(
    private val root: File,
    private val key: (Boolean) -> SecretKey,
    private val destroy: () -> Unit,
) {
    constructor(context: Context) : this(context.noBackupFilesDir, { deviceEncryptionKey(ALIAS, it) }, {
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(ALIAS) }
    })

    private val file = File(root, "openai-voice-v1.enc").toPath()
    private val pending = file.resolveSibling("${file.fileName}.pending")

    @Synchronized fun read(): OpenAiKey? {
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return null
        check(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) in 30L..541L)
        val envelope = Files.readAllBytes(file)
        check(envelope[0] == VERSION)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, envelope, 1, 12))
        cipher.updateAAD(AAD)
        val plain = cipher.doFinal(envelope, 13, envelope.size - 13)
        return try { checkNotNull(OpenAiKey.parse(String(plain, Charsets.US_ASCII))) }
        finally { plain.fill(0) }
    }

    fun status(): OpenAiKeyStatus = try {
        if (read() == null) OpenAiKeyStatus.ABSENT else OpenAiKeyStatus.REGISTERED
    } catch (_: Exception) { OpenAiKeyStatus.UNREADABLE }

    @Synchronized fun update(value: OpenAiKey?): Boolean = try {
        if (value == null) {
            destroy()
            Files.deleteIfExists(pending)
            Files.deleteIfExists(file)
        } else {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key(true))
            cipher.updateAAD(AAD)
            check(cipher.iv.size == 12)
            val plain = value.bytes()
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
        const val ALIAS = "hey_tesla_openai_voice_aes_gcm_v1"
        val AAD = "heytesla.openai-voice.v1".toByteArray(Charsets.US_ASCII)
    }
}
