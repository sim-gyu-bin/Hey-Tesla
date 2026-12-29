package com.heytesla.app.fleet

import android.content.Context
import com.heytesla.app.vehicle.key.deviceEncryptionKey
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class FleetTokens(
    val accessToken: String,
    val refreshToken: String,
    val expiresAtEpochMs: Long,
) {
    override fun toString(): String = "FleetTokens(REDACTED)"
}

/**
 * OAuth Access/Refresh Token 암호화 저장소.
 * Refresh Token Rotation 시 원자 rename + fd.sync로 토큰 유실을 방지한다.
 */
internal class FleetTokenStore(
    private val root: File,
    private val key: (Boolean) -> SecretKey,
    private val destroy: () -> Unit,
) {
    constructor(context: Context) : this(
        context.noBackupFilesDir,
        { deviceEncryptionKey(ALIAS, it) },
        { KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(ALIAS) } },
    )

    private val file = File(root, FILE_NAME).toPath()
    private val pending = file.resolveSibling("$FILE_NAME.pending")

    @Synchronized
    fun read(): FleetTokens? {
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return null
        check(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) in 32L..32768L)
        val envelope = Files.readAllBytes(file)
        check(envelope[0] == VERSION)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, envelope, 1, 12))
        cipher.updateAAD(AAD)
        val plain = cipher.doFinal(envelope, 13, envelope.size - 13)
        return try {
            val json = JSONObject(String(plain, Charsets.UTF_8))
            val access = json.getString("accessToken")
            val refresh = json.getString("refreshToken")
            val expiresAt = json.getLong("expiresAtEpochMs")
            check(access.isNotBlank() && refresh.isNotBlank() && expiresAt > 0L)
            FleetTokens(access, refresh, expiresAt)
        } finally {
            plain.fill(0)
        }
    }

    fun status(): Pair<FleetAuthStatus, FleetTokens?> = try {
        val tokens = read()
        if (tokens == null) FleetAuthStatus.SIGNED_OUT to null
        else FleetAuthStatus.SIGNED_IN to tokens
    } catch (_: Exception) {
        FleetAuthStatus.UNREADABLE to null
    }

    @Synchronized
    fun save(tokens: FleetTokens?): Boolean = try {
        if (tokens == null) {
            destroy()
            Files.deleteIfExists(pending)
            Files.deleteIfExists(file)
        } else {
            val json = JSONObject().apply {
                put("accessToken", tokens.accessToken)
                put("refreshToken", tokens.refreshToken)
                put("expiresAtEpochMs", tokens.expiresAtEpochMs)
            }.toString()
            val plain = json.toByteArray(Charsets.UTF_8)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key(true))
            cipher.updateAAD(AAD)
            check(cipher.iv.size == 12)
            val encrypted = try { cipher.doFinal(plain) } finally { plain.fill(0) }
            FileOutputStream(pending.toFile()).use {
                it.write(VERSION.toInt())
                it.write(cipher.iv)
                it.write(encrypted)
                it.fd.sync()
            }
            Files.move(pending, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
        syncDir(root)
        true
    } catch (_: Exception) {
        false
    }

    private companion object {
        const val VERSION: Byte = 1
        const val FILE_NAME = "tesla-fleet-tokens-v1.enc"
        const val ALIAS = "hey_tesla_fleet_tokens_aes_gcm_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        val AAD = "heytesla.fleet-tokens.v1".toByteArray(Charsets.US_ASCII)
    }
}

/**
 * Bolt SDK `saveSessionInfo()` / `loadSessionInfo()` 민감 세션 캐시용 암호화 저장소.
 * 세션 캐시가 유효하면 앱 재시작 후에도 추가 핸드셰이크를 생략한다.
 */
internal class FleetSessionCacheStore(
    private val root: File,
    private val key: (Boolean) -> SecretKey,
    private val destroy: () -> Unit,
) {
    constructor(context: Context) : this(
        context.noBackupFilesDir,
        { deviceEncryptionKey(ALIAS, it) },
        { KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(ALIAS) } },
    )

    private val file = File(root, FILE_NAME).toPath()
    private val pending = file.resolveSibling("$FILE_NAME.pending")

    @Synchronized
    fun read(): String? {
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return null
        return try {
            check(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) in 32L..65536L)
            val envelope = Files.readAllBytes(file)
            check(envelope[0] == VERSION)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, envelope, 1, 12))
            cipher.updateAAD(AAD)
            val plain = cipher.doFinal(envelope, 13, envelope.size - 13)
            try { String(plain, Charsets.UTF_8).takeIf(String::isNotBlank) } finally { plain.fill(0) }
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    fun save(sessionBase64: String?): Boolean = try {
        if (sessionBase64.isNullOrBlank()) {
            destroy()
            Files.deleteIfExists(pending)
            Files.deleteIfExists(file)
        } else {
            val plain = sessionBase64.toByteArray(Charsets.UTF_8)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key(true))
            cipher.updateAAD(AAD)
            check(cipher.iv.size == 12)
            val encrypted = try { cipher.doFinal(plain) } finally { plain.fill(0) }
            FileOutputStream(pending.toFile()).use {
                it.write(VERSION.toInt())
                it.write(cipher.iv)
                it.write(encrypted)
                it.fd.sync()
            }
            Files.move(pending, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
        syncDir(root)
        true
    } catch (_: Exception) {
        false
    }

    private companion object {
        const val VERSION: Byte = 1
        const val FILE_NAME = "tesla-fleet-session-v1.enc"
        const val ALIAS = "hey_tesla_fleet_session_aes_gcm_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        val AAD = "heytesla.fleet-session.v1".toByteArray(Charsets.US_ASCII)
    }
}
