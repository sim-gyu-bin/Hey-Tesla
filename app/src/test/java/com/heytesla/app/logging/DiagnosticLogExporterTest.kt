package com.heytesla.app.logging

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.util.zip.ZipFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DiagnosticLogExporterTest {
    @get:Rule val temp = TemporaryFolder()
    private val now = Instant.parse("2027-01-02T03:04:05Z")
    private val source by lazy { temp.newFolder("no_backup") }
    private val cache by lazy { temp.newFolder("cache") }
    private val exporter by lazy { DiagnosticLogExporter(source, cache, "1.3.5 (121)") { now } }

    @Test fun exportsEligibleFilesWithoutCopyingCredentialsOrPrivateDirectories() {
        val event = event(1)
        put("field-diagnostics/events-v2.jsonl", event)
        put("field-diagnostics/events-v2.1.jsonl", event(2))
        put("field-diagnostics/events-v2.2.jsonl", event(3))
        put("product-voice-transcripts/recent.json", transcript("프렁크 열어줘"))
        val secret = "PRIVATE_FIXTURE_ID_NOT_FOR_EXPORT"
        put("product-voice-transcripts/older.json", transcript(secret))
        val recording = "speech-recordings/3f2ca53f-2a71-4173-8caf-39d224146825/audio.wav"
        val audio = byteArrayOf(1, 2, 3)
        put(recording, audio)
        put(recording.replace("audio.wav", "capture.json"), secret)
        val excluded = listOf("gemini-voice-v1.enc", "openai-voice-v1.enc", "tesla-fleet-imported-key-v1.enc",
            "vehicle-vin/vin.txt", "vehicle-vin-tests/sample.wav", "shared_prefs/voice.xml", "user-key.pem",
            "product-voice-transcripts/tmp.json.tmp", "speech-recordings/nested/leak.wav")
        excluded.forEach { put(it, secret) }

        ZipFile(requireNotNull(exporter.exportZip())).use { zip ->
            assertEquals(setOf("summary.txt", "field-diagnostics/events-v2.jsonl", "field-diagnostics/events-v2.1.jsonl",
                "product-voice-transcripts/recent.json", "product-voice-transcripts/older.json", recording),
                zip.entries().asSequence().map { it.name }.toSet())
            assertEquals(event, zip.text("field-diagnostics/events-v2.jsonl"))
            assertArrayEquals(audio, zip.getInputStream(zip.getEntry(recording)).readBytes())
            val summary = zip.text("summary.txt")
            assertTrue(summary.contains(recording))
            assertTrue(summary.contains("프렁크 열어줘"))
            assertFalse(summary.contains(secret))
            assertFalse(zip.text("product-voice-transcripts/older.json").contains(secret))
        }
        val copied = requireNotNull(exporter.buildSummaryText())
        assertTrue(copied.contains("1.3.5 (121)"))
        assertTrue(copied.contains("GEMINI_LIVE · ACCEPTED · 수음 560ms · peakRms=1234"))
        assertFalse(copied.contains(secret))
        assertEquals(transcript(secret), File(source, "product-voice-transcripts/older.json").readText())
        assertTrue(excluded.all { File(source, it).isFile })
    }

    @Test fun skipsSymlinksDirectoriesAndPathEscape() {
        val outside = temp.newFolder("outside")
        val other = File(outside, "outside.json").apply { writeText(transcript("공유하면 안 됨")) }
        val file = put("product-voice-transcripts/own.json", transcript("내 문장"))
        Files.createSymbolicLink(file.resolveSibling("alias.json").toPath(), other.toPath())
        File(source, "product-voice-transcripts/folder.json").mkdir()
        val recordings = File(source, "speech-recordings").apply { mkdir() }
        Files.createSymbolicLink(File(recordings, "00000000-0000-0000-0000-000000000000").toPath(), outside.toPath())
        Files.createSymbolicLink(File(source, "field-diagnostics").toPath(), outside.toPath())
        ZipFile(requireNotNull(exporter.exportZip())).use { zip ->
            assertEquals(setOf("summary.txt", "product-voice-transcripts/own.json"),
                zip.entries().asSequence().map { it.name }.toSet())
        }
        assertFalse(requireNotNull(exporter.buildSummaryText()).contains("공유하면 안 됨"))
        assertTrue(other.isFile)
    }

    @Test fun limitsCountsByMtimeAndCapsEventTail() {
        for (i in 1..61) {
            val file = put("product-voice-transcripts/result$i.json", transcript("프렁크"))
            Files.setLastModifiedTime(file.toPath(), FileTime.fromMillis(i.toLong() * 1000))
        }
        for (i in 1..12) {
            val file = put("speech-recordings/rec$i.wav", byteArrayOf(7))
            Files.setLastModifiedTime(file.toPath(), FileTime.fromMillis(i.toLong() * 1000))
        }
        put("field-diagnostics/events-v2.jsonl", (1..80).joinToString("") { event(it) } + event(81).trimEnd())
        ZipFile(requireNotNull(exporter.exportZip())).use { zip ->
            val paths = zip.entries().asSequence().map { it.name }.toSet()
            assertEquals((12..61).map { "product-voice-transcripts/result$it.json" }.toSet(),
                paths.filter { it.endsWith(".json") }.toSet())
            assertEquals((3..12).map { "speech-recordings/rec$it.wav" }.toSet(),
                paths.filter { it.endsWith(".wav") }.toSet())
        }
        val lines = requireNotNull(exporter.buildSummaryText()).lines()
        assertEquals(10, lines.count { "GEMINI_LIVE" in it })
        val events = lines.filter { "EVENT_CASE_" in it }
        assertEquals(60, events.size)
        assertTrue(events.first().endsWith("EVENT_CASE_21"))
        assertTrue(events.last().endsWith("EVENT_CASE_80"))
    }

    @Test fun enforcesUncompressedBudgetAndKeepsOriginals() {
        put("speech-recordings/huge.wav", ByteArray(DiagnosticLogExporter.MAX_INPUT_BYTES))
        put("speech-recordings/large.wav", ByteArray(7 * 1024 * 1024))
        put("speech-recordings/overflow.wav", ByteArray(2 * 1024 * 1024))
        Files.setLastModifiedTime(File(source, "speech-recordings/overflow.wav").toPath(), FileTime.fromMillis(1_000))
        ZipFile(requireNotNull(exporter.exportZip())).use { zip ->
            val entries = zip.entries().asSequence().toList()
            assertEquals(setOf("summary.txt", "speech-recordings/large.wav"), entries.map { it.name }.toSet())
            assertTrue(entries.sumOf { it.size } <= DiagnosticLogExporter.MAX_INPUT_BYTES)
        }
        assertEquals(3, File(source, "speech-recordings").listFiles()!!.size)
    }

    @Test fun noLogsProducesNoZipAndCleanupTouchesOnlyStaleGeneratedZips() {
        put("field-diagnostics/events-v2.jsonl", "")
        assertNull(exporter.buildSummaryText())
        assertNull(exporter.exportZip())
        val dir = File(cache, "diagnostic-exports")
        assertFalse(dir.exists())
        assertTrue(dir.mkdir())
        val old = File(dir, "heytesla-logs-20261229-030405.zip").apply { writeText("old") }
        val other = File(dir, "unrelated.zip").apply { writeText("keep") }
        for (file in listOf(old, other)) Files.setLastModifiedTime(file.toPath(), FileTime.from(now.minusSeconds(180_000)))
        val linked = File(dir, "heytesla-logs-20261228-030405.zip")
        Files.createSymbolicLink(linked.toPath(), other.toPath())
        put("field-diagnostics/events-v2.jsonl", event(1))
        val exported = requireNotNull(exporter.exportZip())
        Files.setLastModifiedTime(exported.toPath(), FileTime.from(now))
        assertNotEquals(exported, exporter.exportZip())
        assertTrue(exported.isFile)
        assertFalse(old.exists())
        assertTrue(other.isFile)
        assertTrue(Files.isSymbolicLink(linked.toPath()))
    }

    private fun event(i: Int) = """{"wallMs":1798859045000,"elapsedMs":$i,"event":"EVENT_CASE_$i"}""" + "\n"
    private fun transcript(text: String) = """{"wallTimeMs":1798859045000,"text":"$text","reason":"VOICE_TRIAL_DONE","diagnostic":{"engine":"GEMINI_LIVE","outcome":"ACCEPTED","captureMs":560,"peakRms":1234}}"""
    private fun put(path: String, text: String): File = put(path, text.toByteArray(Charsets.UTF_8))
    private fun put(path: String, bytes: ByteArray): File = File(source, path).apply {
        parentFile!!.mkdirs()
        writeBytes(bytes)
    }
    private fun ZipFile.text(name: String) = getInputStream(getEntry(name)).bufferedReader().use { it.readText() }
}
