package com.heytesla.app.fleet

import android.content.Context
import com.heytesla.app.vehicle.key.deviceEncryptionKey
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.KeyPair
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Fleet 공유 키 전용. 파일이 있지만 인증에 실패하면 기기 키를 몰래 사용하지 않는다. */
internal class FleetImportedKeyStore(private val root: File, private val key: (Boolean) -> SecretKey) {
    constructor(context: Context) : this(context.noBackupFilesDir, {
        deviceEncryptionKey("hey_tesla_fleet_import_aes_gcm_v1", it)
    })

    private val file = File(root, "tesla-fleet-imported-key-v1.enc").toPath()
    private val pending = file.resolveSibling("${file.fileName}.pending")
    private val aad = "heytesla.fleet-imported-key.v1".toByteArray(Charsets.US_ASCII)

    fun present() = !Files.notExists(file, LinkOption.NOFOLLOW_LINKS)

    @Synchronized
    fun read(): KeyPair? {
        if (!present()) return null
        check(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) in 32..4096L)
        val encrypted = Files.readAllBytes(file)
        check(encrypted[0].toInt() == 1)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, encrypted, 1, 12))
        cipher.updateAAD(aad)
        return cipher.doFinal(encrypted, 13, encrypted.size - 13).wiping { plain ->
            val data = ByteBuffer.wrap(plain)
            val length = data.int
            require(length in 1 until data.remaining())
            val pair = ByteArray(length).wiping { data.get(it); FleetSigningPem.decode(it) }
            pair.public.encoded.wiping { check(data == ByteBuffer.wrap(it)) }
            pair
        }
    }

    @Synchronized
    fun save(pair: KeyPair?) {
        if (pair == null) {
            Files.deleteIfExists(file)
        } else {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key(true))
            cipher.updateAAD(aad)
            check(cipher.iv.size == 12)
            val encrypted = pair.private.encoded.wiping { secret ->
                pair.public.encoded.wiping { publicDer ->
                    ByteArray(4 + secret.size + publicDer.size).wiping { plain ->
                        ByteBuffer.wrap(plain).putInt(secret.size).put(secret).put(publicDer)
                        cipher.doFinal(plain)
                    }
                }
            }
            FileOutputStream(pending.toFile()).use {
                it.write(1)
                it.write(cipher.iv)
                it.write(encrypted)
                it.fd.sync()
            }
            Files.move(pending, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
        syncDir(root)
    }
}
