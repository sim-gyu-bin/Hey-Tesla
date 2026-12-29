package com.heytesla.app.speech.product

import com.heytesla.app.logging.ProductVoiceDiagnosticJson
import java.nio.file.Files
import javax.crypto.KeyGenerator
import org.junit.Assert.*
import org.junit.Test

class OpenAiKeyStoreTest {
    @Test fun ciphertextOnlyReplacementCorruptionAndScopedDeletion() {
        val root = Files.createTempDirectory("stt-credential").toFile()
        val other = root.resolve("unrelated.enc").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        var material = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        var removed = false
        fun store() = OpenAiKeyStore(root, { check(!removed); material }, { removed = true })
        val token = "sk-" + "a".repeat(50)
        val key = requireNotNull(OpenAiKey.parse(token))
        assertNull(OpenAiKey.parse(token + "\r\nHeader: injected"))
        assertNull(OpenAiKey.parse("not a credential"))
        assertFalse(key.toString().contains(token))
        assertEquals(OpenAiKeyStatus.ABSENT, store().status())
        val duringWrite = OpenAiKeyStatus.SAVING.reader(store())
        val unreadable = OpenAiKeyStatus.UNREADABLE.reader(store())
        assertTrue(store().update(key))
        assertNull(duringWrite())
        assertTrue(runCatching { unreadable() }.isFailure)
        assertNotNull(OpenAiKeyStatus.REGISTERED.reader(store())())
        val encrypted = root.listFiles()!!.single { it != other }
        assertFalse(encrypted.readText().contains(token))
        assertTrue(store().read()!!.authorization() == key.authorization())
        val replacement = requireNotNull(OpenAiKey.parse(token + "b"))
        assertTrue(store().update(replacement))
        assertTrue(store().read()!!.authorization() == replacement.authorization())
        val good = encrypted.readBytes()
        encrypted.writeBytes(good.clone().apply { this[lastIndex] = (last().toInt() xor 1).toByte() })
        assertEquals(OpenAiKeyStatus.UNREADABLE, store().status())
        encrypted.writeBytes(good)
        material = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        assertEquals(OpenAiKeyStatus.UNREADABLE, store().status())
        assertTrue(store().update(null))
        assertTrue(removed)
        assertEquals(OpenAiKeyStatus.ABSENT, store().status())
        assertArrayEquals(byteArrayOf(1, 2, 3), other.readBytes())
    }

    @Test fun fullReviewAndFailedReviewAreDistinctAndDoNotChangeDedicatedSchema() {
        val reason = ProductVoiceGuardReason.INTERNAL_GAP
        val live = ProductVoiceDiagnostic("ACCEPTED", utteranceBytes = 64_000, decodeMs = 100,
            microphoneReleased = true, streamCleanupConfirmed = true, recognizerCleanupConfirmed = true,
            engine = VoiceEngine.OPENAI_LIVE, fullLiveGuard = reason)
        val failed = live.copy(outcome = "FAILURE", decodeMs = null, engine = null, fullLiveGuard = null,
            guardReason = reason, fallback = VoiceFallback.FINAL_TIMEOUT)
        fun json(d: ProductVoiceDiagnostic, general: Boolean = true) =
            buildString { ProductVoiceDiagnosticJson.appendTo(this, d, general) }
        assertTrue(json(live).contains("\"fullLiveGuard\":\"${reason.code}\""))
        assertFalse(json(live).contains("guardReason"))
        assertTrue(json(failed).contains("\"guardLiveFailure\":\"FINAL_TIMEOUT\""))
        assertTrue(json(failed).contains("\"guardReason\":\"${reason.code}\""))
        assertFalse(json(failed).contains("fallback"))
        assertFalse(json(live, false).contains("fullLiveGuard"))
        assertFalse(json(failed, false).contains("guardLiveFailure"))
    }

    @Test fun diagnosticProjectionOnlyAllowsFixedRouteCodes() {
        val observation = ProductVoiceDiagnostic("GRAMMAR_NO_MATCH", microphoneReleased = true,
            streamCleanupConfirmed = true, engine = VoiceEngine.ZIPFORMER, fallback = VoiceFallback.AUTH)
        val log = buildString { ProductVoiceDiagnosticJson.appendTo(this, observation) }
        assertTrue(log.contains("\"engine\":\"ZIPFORMER\""))
        assertTrue(log.contains("\"fallback\":\"AUTH\""))
        for (reason in listOf(VoiceFallback.CONNECT_TIMEOUT, VoiceFallback.FINAL_TIMEOUT)) {
            val timeout = observation.copy(fallback = reason)
            assertTrue(buildString { ProductVoiceDiagnosticJson.appendTo(this, timeout) }
                .contains("\"fallback\":\"${reason.name}\""))
            assertFalse(buildString { ProductVoiceDiagnosticJson.appendTo(this, timeout, includeGuardReason = false) }
                .contains("fallback"))
        }
        val live = buildString { ProductVoiceDiagnosticJson.appendTo(this, observation.copy(engine = VoiceEngine.OPENAI_LIVE)) }
        assertFalse(live.contains("fallback"))
        assertFalse(live.contains("sk-"))
    }
}
