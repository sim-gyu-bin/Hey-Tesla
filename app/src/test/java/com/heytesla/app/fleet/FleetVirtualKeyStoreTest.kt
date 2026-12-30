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
import javax.crypto.KeyGenerator

internal fun signingTestPem(der: ByteArray, type: String = "PRIVATE KEY"): ByteArray =
    der.wiping { bytes ->
        Base64.getEncoder().encode(bytes).wiping { body ->
            val header = "-----BEGIN $type-----\n".toByteArray()
            val footer = "\n-----END $type-----\n".toByteArray()
            java.nio.ByteBuffer.allocate(header.size + body.size + footer.size)
                .put(header).put(body).put(footer).array()
        }
    }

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

    @get:org.junit.Rule val temp = org.junit.rules.TemporaryFolder()

    private fun fullPair() = generateSequence { generateP256Pair() }.first {
        FleetVirtualKeyStore.hasFull32ByteCoordinates(it.public as ECPublicKey)
    }

    private fun sec1(pair: java.security.KeyPair, includePoint: Boolean): ByteArray {
        val scalar = (pair.private as java.security.interfaces.ECPrivateKey).s.toByteArray()
        return scalar.wiping {
            val size = minOf(32, it.size)
            val der = java.nio.ByteBuffer.allocate(if (includePoint) 121 else 51)
            der.put(byteArrayOf(48, (der.capacity() - 2).toByte(), 2, 1, 1, 4, 32))
            der.position(7 + 32 - size)
            der.put(it, it.size - size, size)
            der.put(byteArrayOf(-96, 10, 6, 8, 42, -122, 72, -50, 61, 3, 1, 7))
            if (includePoint) {
                der.put(byteArrayOf(-95, 68, 3, 66, 0)).put(uncompressedSec1(pair.public as ECPublicKey))
            }
            der.array()
        }
    }

    @Test
    fun sec1WithAndWithoutPointAndPkcs8DeriveSamePublicKeyAndSharedSecret() = runBlocking {
        val pair = fullPair()
        val vehicle = uncompressedSec1(generateP256Pair().public as ECPublicKey)
        val expected = FleetVirtualKeyStore(pair).fetchSharedSecret(vehicle)
        for (pem in listOf(
            signingTestPem(sec1(pair, true), "EC PRIVATE KEY"),
            signingTestPem(sec1(pair, false), "EC PRIVATE KEY"),
            signingTestPem(pair.private.encoded),
        )) {
            val parsed = FleetSigningPem.parse(pem)
            assertTrue(pem.all { it == 0.toByte() })
            assertArrayEquals(pair.public.encoded, parsed.public.encoded)
            assertTrue(expected.contentEquals(FleetVirtualKeyStore(parsed).fetchSharedSecret(vehicle)))
        }
    }

    @Test
    fun rejectsWrongCurveMismatchedPointInvalidScalarAndBrokenPem() {
        val pair = fullPair()
        val otherCurve = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp384r1"))
        }.generateKeyPair()
        fun reject(input: ByteArray) {
            assertTrue(runCatching { FleetSigningPem.parse(input) }.isFailure)
            assertTrue(input.all { it == 0.toByte() })
        }
        reject(signingTestPem(otherCurve.private.encoded))
        reject(signingTestPem(sec1(pair, true).apply { this[50] = 8 }, "EC PRIVATE KEY"))
        reject(signingTestPem(sec1(pair, true).apply { this[120] = (last().toInt() xor 1).toByte() }, "EC PRIVATE KEY"))
        for (value in listOf(0.toByte(), (-1).toByte())) {
            reject(signingTestPem(sec1(pair, false).apply { fill(value, 7, 39) }, "EC PRIVATE KEY"))
        }
        reject(signingTestPem(pair.private.encoded).apply { this[32] = '!'.code.toByte() })
        reject("invalid".toByteArray())
    }

    @Test
    fun encryptedImportSurvivesRestartRejectsTamperingAndRestoresOriginalDeviceKey() {
        val root = temp.newFolder()
        val aes = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val device = fullPair()
        val shared = fullPair()
        val imported = FleetImportedKeyStore(root) { aes }
        fun reopen() = FleetVirtualKeyStore(device, imported)
        val store = reopen()
        val original = store.publicKeyFingerprint()
        assertTrue(runCatching { store.replace(signingTestPem(shared.private.encoded)) { false } }.isFailure)
        assertFalse(imported.present())
        store.replace(signingTestPem(sec1(shared, true), "EC PRIVATE KEY")) { true }
        val restored = reopen()
        assertTrue(restored.usingImportedKey)
        assertEquals(FleetVirtualKeyStore(shared).publicKeyPem(), restored.publicKeyPem())
        assertEquals(store.publicKeyFingerprint(), restored.publicKeyFingerprint())
        val file = root.listFiles()!!.single()
        val ciphertext = file.readBytes()
        shared.private.encoded.wiping { der ->
            assertFalse((0..ciphertext.size - der.size).any { pos ->
                java.util.Arrays.equals(ciphertext, pos, pos + der.size, der, 0, der.size)
            })
        }
        ciphertext[ciphertext.lastIndex] = (ciphertext.last().toInt() xor 1).toByte()
        file.writeBytes(ciphertext)
        val damaged = reopen()
        assertFalse(damaged.isReady())
        damaged.replace(null) { true }
        assertFalse(imported.present())
        assertFalse(damaged.usingImportedKey)
        assertEquals(original, reopen().publicKeyFingerprint())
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
