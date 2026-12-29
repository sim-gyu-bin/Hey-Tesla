package com.heytesla.app.fleet

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.KeyAgreement

class FleetVirtualKeyStoreTest {
    private fun generateP256Pair() = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    private fun uncompressedSec1(publicKey: ECPublicKey): ByteArray {
        fun pad32(value: BigInteger): ByteArray {
            val raw = value.toByteArray()
            val out = ByteArray(32)
            val srcOffset = if (raw.size > 32) raw.size - 32 else 0
            val dstOffset = if (raw.size < 32) 32 - raw.size else 0
            val len = minOf(32, raw.size)
            System.arraycopy(raw, srcOffset, out, dstOffset, len)
            return out
        }
        return byteArrayOf(0x04) + pad32(publicKey.w.affineX) + pad32(publicKey.w.affineY)
    }

    @Test
    fun pemExportMatchesDerAndFingerprintIsStable() {
        val pair = generateP256Pair()
        val store = FleetVirtualKeyStore(pair)
        assertTrue(store.isReady())
        val pem = store.publicKeyPem()
        assertTrue(pem.startsWith("-----BEGIN PUBLIC KEY-----\n"))
        assertTrue(pem.endsWith("\n-----END PUBLIC KEY-----\n"))
        val stripped = pem
            .removePrefix("-----BEGIN PUBLIC KEY-----")
            .removeSuffix("-----END PUBLIC KEY-----\n")
            .replace("\n", "")
        val decodedDer = Base64.getDecoder().decode(stripped)
        assertArrayEquals(store.publicKeyDerBytes(), decodedDer)
        val parsed = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(decodedDer)) as ECPublicKey
        assertEquals((pair.public as ECPublicKey).w, parsed.w)
        assertEquals(12, store.publicKeyFingerprint().length)
        assertEquals("FleetVirtualKeyStore(REDACTED)", store.toString())
    }

    @Test
    fun sharedSecretMatchesVehiclePeerEcdhSha1TruncatedTo16Bytes() = runBlocking {
        val appPair = generateP256Pair()
        val vehiclePair = generateP256Pair()
        val store = FleetVirtualKeyStore(appPair)

        val vehicleSec1 = uncompressedSec1(vehiclePair.public as ECPublicKey)
        assertEquals(65, vehicleSec1.size)

        val appDerived = store.fetchSharedSecret(vehicleSec1)
        assertEquals(16, appDerived.size)

        val peerSharedX = KeyAgreement.getInstance("ECDH").run {
            init(vehiclePair.private)
            doPhase(appPair.public, true)
            generateSecret()
        }
        val expected = MessageDigest.getInstance("SHA-1").digest(peerSharedX).copyOf(16)
        assertArrayEquals(expected, appDerived)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsMalformedVehiclePublicKey() {
        val store = FleetVirtualKeyStore(generateP256Pair())
        runBlocking {
            store.fetchSharedSecret(ByteArray(32) { 0x04 })
        }
        assertFalse(true)
    }
}
