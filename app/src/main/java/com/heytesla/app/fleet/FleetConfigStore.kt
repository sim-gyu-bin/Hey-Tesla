package com.heytesla.app.fleet

import android.content.Context
import com.boltfortesla.teslafleetsdk.TeslaFleetApi
import com.heytesla.app.vehicle.key.deviceEncryptionKey
import org.json.JSONObject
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

/**
 * 개인 전용 Tesla Developer OAuth 설정. Client Secret은 기기 내부 AES-256-GCM 저장소에만 보관한다.
 * 로그·예외·UI 상태에 평문 Secret을 노출하지 않는다.
 */
data class FleetConfig(
    val clientId: String,
    val clientSecret: String,
    val domain: String,
    val redirectUri: String = DEFAULT_REDIRECT_URI,
    val region: TeslaFleetApi.Region = TeslaFleetApi.Region.NA_APAC,
) {
    override fun toString(): String = "FleetConfig(REDACTED)"

    companion object {
        const val DEFAULT_REDIRECT_URI = "heytesla://oauth/callback"
        private val domainRegex = Regex("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)+$")

        fun normalizeDomain(raw: String): String = raw.trim()
            .removePrefix("https://")
            .removePrefix("http://")
            .trimEnd('/')
            .lowercase()

        fun parse(
            clientId: String,
            clientSecret: String,
            domain: String,
            redirectUri: String = DEFAULT_REDIRECT_URI,
            region: TeslaFleetApi.Region = TeslaFleetApi.Region.NA_APAC,
        ): FleetConfig? {
            val id = clientId.trim()
            val secret = clientSecret.trim()
            val host = normalizeDomain(domain)
            val redirect = redirectUri.trim().ifEmpty { DEFAULT_REDIRECT_URI }
            if (id.length !in 8..256 || id.any { it.isWhitespace() || it.code < 0x21 || it.code > 0x7E }) return null
            if (secret.length !in 8..512 || secret.any { it.isWhitespace() || it.code < 0x21 || it.code > 0x7E }) return null
            if (host.length !in 4..253 || !domainRegex.matches(host)) return null
            if (!redirect.startsWith("heytesla://") && !redirect.startsWith("https://")) return null
            if (redirect.length > 256 || redirect.any { it.isWhitespace() }) return null
            return FleetConfig(id, secret, host, redirect, region)
        }
    }
}

internal class FleetConfigStore(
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
    fun read(): FleetConfig? {
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return null
        check(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) in 32L..8192L)
        val envelope = Files.readAllBytes(file)
        check(envelope[0] == VERSION)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, envelope, 1, 12))
        cipher.updateAAD(AAD)
        val plain = cipher.doFinal(envelope, 13, envelope.size - 13)
        return try {
            val json = JSONObject(String(plain, Charsets.UTF_8))
            val regionName = json.optString("region", TeslaFleetApi.Region.NA_APAC.name)
            val region = TeslaFleetApi.Region.entries.firstOrNull { it.name == regionName }
                ?: TeslaFleetApi.Region.NA_APAC
            checkNotNull(
                FleetConfig.parse(
                    clientId = json.getString("clientId"),
                    clientSecret = json.getString("clientSecret"),
                    domain = json.getString("domain"),
                    redirectUri = json.optString("redirectUri", FleetConfig.DEFAULT_REDIRECT_URI),
                    region = region,
                ),
            )
        } finally {
            plain.fill(0)
        }
    }

    fun status(): Pair<FleetConfigStatus, FleetConfig?> = try {
        val value = read()
        if (value == null) FleetConfigStatus.UNCONFIGURED to null
        else FleetConfigStatus.READY to value
    } catch (_: Exception) {
        FleetConfigStatus.UNREADABLE to null
    }

    @Synchronized
    fun save(config: FleetConfig?): Boolean = try {
        if (config == null) {
            destroy()
            Files.deleteIfExists(pending)
            Files.deleteIfExists(file)
        } else {
            val json = JSONObject().apply {
                put("clientId", config.clientId)
                put("clientSecret", config.clientSecret)
                put("domain", config.domain)
                put("redirectUri", config.redirectUri)
                put("region", config.region.name)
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
        const val FILE_NAME = "tesla-fleet-config-v1.enc"
        const val ALIAS = "hey_tesla_fleet_config_aes_gcm_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        val AAD = "heytesla.fleet-config.v1".toByteArray(Charsets.US_ASCII)
    }
}

internal fun syncDir(root: File) {
    try {
        FileChannel.open(root.toPath(), StandardOpenOption.READ).use { it.force(true) }
    } catch (_: Exception) {
        // 일부 호스트/파일시스템은 디렉터리 fsync를 지원하지 않는다.
    }
}
