package com.heytesla.app.fleet

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.boltfortesla.teslafleetsdk.TeslaFleetApi
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import java.util.Locale
import javax.crypto.KeyAgreement

/**
 * Tesla Virtual Key용 EC P-256 키쌍을 AndroidKeyStore(PURPOSE_AGREE_KEY)에 생성·보관한다.
 * - 개인키는 KeyStore 외부로 추출하지 않는다.
 * - SharedSecretFetcher 구현으로 Bolt SDK에 128-bit 세션 키(SHA-1(ECDH_X)[0..15])를 공급한다.
 * - X.509 DER 공개키를 PEM으로 내보내 정적 호스팅(`/.well-known/appspecific/com.tesla.3p.public-key.pem`)에 사용한다.
 */
internal class FleetVirtualKeyStore private constructor(
    private val keyPairProvider: () -> KeyPair,
    private val keyAgreementProvider: String?,
    private val imported: FleetImportedKeyStore?,
) : TeslaFleetApi.SharedSecretFetcher {

    constructor(imported: FleetImportedKeyStore?) : this(
        keyPairProvider = { loadOrCreateAndroidKeyPair(DEFAULT_ALIAS) },
        keyAgreementProvider = ANDROID_KEYSTORE,
        imported = imported,
    )

    /** JVM 단위 테스트용 생성자. 실제 EC P-256 키쌍으로 PEM·ECDH·SHA-1 파생을 검증한다. */
    internal constructor(testKeyPair: KeyPair, imported: FleetImportedKeyStore? = null) :
        this({ testKeyPair }, null, imported)

    private class Active(val pair: KeyPair, val shared: Boolean)
    @Volatile private var cached: Active? = null

    private fun active(): Active = cached ?: synchronized(this) {
        cached ?: (imported?.read()?.let { Active(it, true) } ?: Active(keyPairProvider(), false))
            .also { cached = it }
    }

    val usingImportedKey: Boolean get() = cached?.shared ?: (imported?.present() == true)

    /** 검증 → 기존 세션 폐기 → 원자 교체. 중간에 종료돼도 새 키에 이전 세션을 붙이지 않는다. */
    @Synchronized
    fun replace(pem: ByteArray?, invalidate: () -> Boolean) {
        val store = checkNotNull(imported)
        val shared = pem?.let(FleetSigningPem::parse)
        val next = Active(shared ?: keyPairProvider(), shared != null)
        check(invalidate())
        store.save(shared)
        cached = next
    }

    fun isReady(): Boolean = try {
        active().pair.public.encoded.isNotEmpty()
    } catch (_: Exception) {
        false
    }

    /** Bolt SDK `TeslaFleetApi.newInstance(clientPublicKey)`가 요구하는 X.509 DER 바이트. */
    fun publicKeyDerBytes(): ByteArray = active().pair.public.encoded

    /** 정적 호스팅용 표준 PEM 문자열. 개인키는 포함하지 않는다. */
    fun publicKeyPem(): String {
        val base64 = publicKeyDerBytes().wiping {
            Base64.getMimeEncoder(64, byteArrayOf('\n'.code.toByte())).encodeToString(it)
        }
        return "-----BEGIN PUBLIC KEY-----\n$base64\n-----END PUBLIC KEY-----\n"
    }

    /** 화면 확인용 비민감 SHA-256 지문 앞 12자리. */
    fun publicKeyFingerprint(): String {
        val digest = publicKeyDerBytes().wiping { MessageDigest.getInstance("SHA-256").digest(it) }
        return digest.wiping { bytes ->
            (0 until 6).joinToString("") { "%02X".format(Locale.ROOT, bytes[it]) }
        }
    }

    /**
     * Tesla vehicle-command 프로토콜 규격:
     * 1) 차량의 65바이트 uncompressed SEC1 공개키(0x04 || X || Y)를 P-256 ECPublicKey로 복원
     * 2) AndroidKeyStore 개인키와 ECDH 수행 → 32바이트 shared X
     * 3) K = SHA-1(shared X)[0..15] (16바이트 / 128-bit) 반환
     */
    override suspend fun fetchSharedSecret(vehiclePublicKey: ByteArray): ByteArray {
        val active = active()
        val pair = active.pair
        val peerKey = decodeUncompressedP256(vehiclePublicKey, (pair.public as ECPublicKey).params)
        val agreement = if (!active.shared && keyAgreementProvider != null) {
            KeyAgreement.getInstance("ECDH", keyAgreementProvider)
        } else {
            KeyAgreement.getInstance("ECDH")
        }
        agreement.init(pair.private)
        agreement.doPhase(peerKey, true)
        val sharedX = agreement.generateSecret()
        var digest: ByteArray? = null
        return try {
            check(sharedX.size == 32) { "ECDH_SECRET_LENGTH_INVALID" }
            digest = MessageDigest.getInstance("SHA-1").digest(sharedX)
            digest.copyOf(16)
        } finally {
            sharedX.fill(0)
            digest?.fill(0)
        }
    }

    override fun toString(): String = "FleetVirtualKeyStore(REDACTED)"

    companion object {
        const val DEFAULT_ALIAS = "hey_tesla_fleet_virtual_key_ec_p256_v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"

        internal fun decodeUncompressedP256(raw: ByteArray, params: ECParameterSpec): PublicKey {
            require(raw.size == 65 && raw[0] == 0x04.toByte()) { "INVALID_UNCOMPRESSED_P256_KEY" }
            val x = BigInteger(1, raw.copyOfRange(1, 33))
            val y = BigInteger(1, raw.copyOfRange(33, 65))
            val spec = ECPublicKeySpec(ECPoint(x, y), params)
            return KeyFactory.getInstance("EC").generatePublic(spec)
        }

        private fun loadOrCreateAndroidKeyPair(alias: String): KeyPair {
            val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (store.containsAlias(alias)) {
                val privateKey = store.getKey(alias, null) as PrivateKey
                val publicKey = store.getCertificate(alias).publicKey
                return KeyPair(publicKey, privateKey)
            }
            // 기기 키는 처음 한 번만 만든다. 공유 키 적용·복원 시 기존 alias를 교체하지 않는다.
            val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
            generator.initialize(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_AGREE_KEY)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setUserAuthenticationRequired(false)
                    .setUnlockedDeviceRequired(false)
                    .build(),
            )
            return generator.generateKeyPair()
        }

        internal fun hasFull32ByteCoordinates(publicKey: ECPublicKey): Boolean =
            publicKey.w.affineX.bitLength() > 248 && publicKey.w.affineY.bitLength() > 248
    }
}
