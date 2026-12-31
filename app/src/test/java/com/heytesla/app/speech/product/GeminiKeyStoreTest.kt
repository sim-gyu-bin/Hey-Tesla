package com.heytesla.app.speech.product

import javax.crypto.KeyGenerator
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GeminiKeyStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val material = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val sample = "AIza" + "x_-0".repeat(8)

    @Test fun acceptsOnlyBoundedAsciiWithoutWhitespaceAndRedacts() {
        for (n in listOf(20, 256)) assertNotNull(GeminiKey.parse("AIza" + "A".repeat(n)))
        assertNotNull(GeminiKey.parse("AQ." + "a_B.0".repeat(20)))
        assertNull(GeminiKey.parse("AQ." + "x".repeat(19)))
        for (s in listOf("", sample.drop(1), "$sample\n", " $sample", sample + "&", "AIza" + "a".repeat(19),
            "AIza" + "z".repeat(257))) assertNull(GeminiKey.parse(s))
        assertEquals("GeminiKey(REDACTED)", GeminiKey.parse(sample).toString())
    }

    @Test fun authenticatedStorageRoundTripAndDeleteAreProviderScoped() {
        var removed = false
        fun store() = GeminiKeyStore(temp.root, { material }, { removed = true })
        val other = temp.root.resolve("sibling.enc").apply { writeBytes(byteArrayOf(1, 2)) }
        assertTrue(store().update(requireNotNull(GeminiKey.parse(sample))))
        val file = temp.root.resolve("gemini-voice-v1.enc")
        assertFalse(file.readText().contains(sample))
        assertTrue(store().read()!!.bytes().contentEquals(sample.toByteArray()))
        file.writeBytes(file.readBytes().apply { this[lastIndex] = (last().toInt() xor 1).toByte() })
        assertEquals(VoiceKeyStatus.UNREADABLE, store().status())
        assertTrue(store().update(null))
        assertTrue(removed)
        assertEquals(VoiceKeyStatus.ABSENT, store().status())
        assertArrayEquals(byteArrayOf(1, 2), other.readBytes())
    }

    @Test fun encryptionErasesTemporaryPlaintext() {
        lateinit var bytes: ByteArray
        val store = object : EncryptedVoiceKeyStore<GeminiKey>(temp.root, { material }, {}, "gemini",
            { key -> key.bytes().also { bytes = it } }, { GeminiKey.parse(it) }) {}
        assertTrue(store.update(requireNotNull(GeminiKey.parse(sample))))
        assertEquals(sample.length, bytes.size)
        assertTrue(bytes.all { it == 0.toByte() })
        assertEquals(VoiceKeyStatus.REGISTERED, store.status())
    }
}
