package com.heytesla.app.logging

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONObject

/** 사용자가 선택해 보낼 복사본만 만든다. 원본과 저장 설정은 읽기 전용이다. */
internal class DiagnosticLogExporter(
    private val noBackupDir: File,
    private val cacheDir: File,
    private val appVersion: String,
    private val now: () -> Instant = Instant::now,
) {
    fun exportZip(): File? = synchronized(exportLock) {
        val inputs = inputs()
        if (inputs.files.isEmpty()) return null
        val cache = cacheDir.canonicalFile.toPath().resolve(EXPORT_DIRECTORY)
        if (!Files.exists(cache, NOFOLLOW_LINKS)) Files.createDirectory(cache)
        if (directory(cache) == null) throw IOException()
        val time = now()
        children(cache).forEach { path ->
            val attrs = attributes(path)
            if (attrs?.isRegularFile == true && zipName.matches(path.fileName.toString()) &&
                attrs.lastModifiedTime().toInstant().isBefore(time.minusSeconds(86_400))) {
                path.toFile().delete()
            }
        }
        for (offset in 0L..60L) {
            val output = cache.resolve("heytesla-logs-${fileTime.format(time.plusSeconds(offset))}.zip")
            val stream = try { Files.newOutputStream(output, WRITE, CREATE_NEW, NOFOLLOW_LINKS) }
            catch (_: FileAlreadyExistsException) { continue }
            var complete = false
            try {
                ZipOutputStream(stream).use { zip ->
                    fun add(name: String, bytes: ByteArray) {
                        zip.putNextEntry(ZipEntry(name))
                        zip.write(bytes)
                        zip.closeEntry()
                    }
                    add("summary.txt", inputs.summary.toByteArray(Charsets.UTF_8))
                    inputs.files.forEach { add(it.name, it.bytes) }
                }
                complete = true
                return output.toFile()
            } finally {
                if (!complete) output.toFile().delete()
            }
        }
        throw IOException()
    }

    fun buildSummaryText(): String? {
        val root = root() ?: return null
        val events = latestEvents(root)
        val voice = transcripts(root).take(MAX_SUMMARY_TRANSCRIPTS).mapNotNull(::readTranscript)
        return if (events.isEmpty() && voice.isEmpty()) null else summary(voice, events)
    }

    private data class Entry(val name: String, val bytes: ByteArray)
    private data class Inputs(val files: List<Entry>, val summary: String)

    private fun inputs(): Inputs {
        val root = root() ?: return Inputs(emptyList(), "")
        val files = mutableListOf<Entry>()
        val voice = mutableListOf<JSONObject>()
        var remaining = MAX_INPUT_BYTES - SUMMARY_BUDGET
        fun add(name: String, bytes: ByteArray?): Boolean {
            if (bytes == null || bytes.size > remaining) return false
            files.add(Entry(name, bytes))
            remaining -= bytes.size
            return true
        }
        directory(root.resolve("field-diagnostics"))?.let { dir ->
            for (name in listOf("events-v2.jsonl", "events-v2.1.jsonl")) {
                add("field-diagnostics/$name", read(dir.resolve(name), minOf(remaining, MAX_EVENT_FILE)))
            }
        }
        for (path in transcripts(root).take(50)) {
            val record = readTranscript(path) ?: continue
            if (add("product-voice-transcripts/${path.fileName}", record.toString().toByteArray(Charsets.UTF_8)) &&
                voice.size < MAX_SUMMARY_TRANSCRIPTS) voice.add(record)
        }
        directory(root.resolve("speech-recordings"))?.let { dir ->
            val paths = children(dir).mapNotNull { path ->
                val name = path.fileName.toString()
                when {
                    wavName.matches(name) -> path
                    uuid.matches(name) -> directory(path)?.resolve("audio.wav")
                    else -> null
                }
            }
            for (path in newest(paths).take(10)) {
                add("speech-recordings/${dir.relativize(path)}", read(path, remaining))
            }
        }
        val summary = summary(voice, latestEvents(root), files.map { it.name })
        check(summary.toByteArray(Charsets.UTF_8).size <= SUMMARY_BUDGET)
        return Inputs(files, summary)
    }

    private fun root(): Path? = if (Files.isDirectory(noBackupDir.toPath(), NOFOLLOW_LINKS)) {
        noBackupDir.canonicalFile.toPath()
    } else null

    private fun transcripts(root: Path): List<Path> = newest(
        children(root.resolve("product-voice-transcripts")).filter { jsonName.matches(it.fileName.toString()) },
    )

    private fun newest(paths: List<Path>): List<Path> = paths.mapNotNull { path ->
        attributes(path)?.takeIf { it.isRegularFile }?.let { path to it.lastModifiedTime() }
    }.sortedWith(compareByDescending<Pair<Path, java.nio.file.attribute.FileTime>> { it.second }
        .thenBy { it.first.toString() }).map { it.first }

    private fun directory(path: Path): Path? = path.takeIf {
        Files.isDirectory(it, NOFOLLOW_LINKS) && it.toRealPath() == it
    }

    private fun children(path: Path): List<Path> = directory(path)?.let {
        Files.newDirectoryStream(it).use { entries -> entries.toList() }
    }.orEmpty()

    private fun attributes(path: Path): BasicFileAttributes? = try {
        if (directory(path.parent) == null) null else Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) { null }

    private fun read(path: Path, limit: Int, tail: Boolean = false): ByteArray? {
        val attrs = attributes(path)?.takeIf { it.isRegularFile } ?: return null
        if (limit <= 0 || attrs.size() <= 0 || (!tail && attrs.size() > limit)) return null
        try {
            Files.newByteChannel(path, READ, NOFOLLOW_LINKS).use { channel ->
                val size = channel.size()
                if (size == 0L || (!tail && size > limit)) return null
                val offset = if (tail) (size - limit).coerceAtLeast(0) else 0
                channel.position(offset)
                val buffer = ByteBuffer.allocate((size - offset).toInt())
                while (buffer.hasRemaining()) if (channel.read(buffer) < 0) return null
                val bytes = buffer.array()
                if (offset == 0L) return bytes
                val newline = bytes.indexOf('\n'.code.toByte())
                return if (newline < 0) null else bytes.copyOfRange(newline + 1, bytes.size)
            }
        } catch (_: NoSuchFileException) { return null }
    }

    private fun readTranscript(path: Path): JSONObject? {
        val source = read(path, MAX_TRANSCRIPT_FILE)?.toString(Charsets.UTF_8)?.let(::parse) ?: return null
        val facts = source.optJSONObject("diagnostic") ?: return null
        val diag = JSONObject()
        code(facts, "engine")?.let { diag.put("engine", it) }
        code(facts, "outcome")?.let { diag.put("outcome", it) }
        for (key in listOf("captureMs", "peakRms", "decodeMs", "loadMs", "utteranceBytes", "voicedBytes")) {
            number(facts, key)?.let { diag.put(key, it) }
        }
        return JSONObject().apply {
            number(source, "wallTimeMs")?.let { put("wallTimeMs", it) }
            code(source, "reason")?.let { put("reason", it) }
            // 자유 텍스트에서 영숫자 식별자·키를 복사하지 않는다. 원래 파일은 바꾸지 않는다.
            (source.opt("text") as? String)?.let { text ->
                put("text", text.takeIf { koreanText.matches(it) } ?: "[가림]")
            }
            put("diagnostic", diag)
        }
    }

    private fun latestEvents(root: Path): List<JSONObject> {
        val tail = read(root.resolve("field-diagnostics/events-v2.jsonl"), MAX_EVENT_TAIL, tail = true) ?: return emptyList()
        // 활성 파일 끝에서 작성 중인 JSON 행은 제외한다.
        return tail.toString(Charsets.UTF_8).substringBeforeLast('\n', "").lineSequence()
            .toList().takeLast(60).mapNotNull(::parse)
    }

    private fun summary(voice: List<JSONObject>, events: List<JSONObject>, names: List<String>? = null) = buildString {
        appendLine("Hey Tesla $appVersion · 진단 요약 (UTC)")
        if (names != null) {
            appendLine("\n내보낸 파일 (${names.size + 1})")
            appendLine("- summary.txt")
            names.forEach { appendLine("- $it") }
        }
        appendLine("\n최근 음성 결과 (최신순)")
        if (voice.isEmpty()) appendLine("없음")
        for (record in voice) {
            val diag = record.getJSONObject("diagnostic")
            appendLine(listOfNotNull(date(record, "wallTimeMs"), code(diag, "engine"), code(diag, "outcome"),
                number(diag, "captureMs")?.let { "수음 ${it}ms" }, number(diag, "peakRms")?.let { "peakRms=$it" },
                code(record, "reason")).joinToString(" · "))
            (record.opt("text") as? String)?.let {
                appendLine("  ${it.take(512)}${if (it.length > 512) "…" else ""}")
            }
        }
        appendLine("\n최근 이벤트 (시간순)")
        var eventsWritten = 0
        for (event in events) {
            val name = code(event, "event") ?: continue
            appendLine(listOfNotNull(date(event, "wallMs"), number(event, "elapsedMs")?.let { "${it}ms" }, name).joinToString(" · "))
            eventsWritten++
        }
        if (eventsWritten == 0) appendLine("없음")
    }

    private fun parse(text: String): JSONObject? = try { JSONObject(text) } catch (_: org.json.JSONException) { null }
    private fun code(json: JSONObject, key: String): String? =
        (json.opt(key) as? String)?.takeIf { it.length <= 128 && codePattern.matches(it) }
    private fun number(json: JSONObject, key: String): Long? = (json.opt(key) as? Number)?.toLong()?.takeIf { it >= 0 }
    private fun date(json: JSONObject, key: String): String? = number(json, key)?.let { Instant.ofEpochMilli(it).toString() }

    companion object {
        const val EXPORT_DIRECTORY = "diagnostic-exports"
        internal const val MAX_INPUT_BYTES = 8 * 1024 * 1024
        private const val MAX_SUMMARY_TRANSCRIPTS = 10
        private const val MAX_EVENT_FILE = 512 * 1024
        private const val MAX_EVENT_TAIL = 64 * 1024
        private const val MAX_TRANSCRIPT_FILE = 32 * 1024
        private const val SUMMARY_BUDGET = 128 * 1024
        private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val jsonName = Regex("[A-Za-z0-9_-]{1,64}\\.json")
        private val wavName = Regex("[A-Za-z0-9_-]{1,64}\\.wav")
        private val codePattern = Regex("(?:[A-Z][A-Z0-9]*(?:_[A-Z0-9]+)+|ACCEPTED|FAILURE|TRUNCATED|PREPARED|EMPTY|SEALED|CLOSED|ZIPFORMER)")
        private val koreanText = Regex("[가-힣ㄱ-ㅎㅏ-ㅣ .,!?'‘’\"“”，？]{1,4096}")
        private val zipName = Regex("heytesla-logs-[0-9]{8}-[0-9]{6}\\.zip")
        private val fileTime = DateTimeFormatter.ofPattern("uuuuMMdd-HHmmss", Locale.ROOT).withZone(ZoneOffset.UTC)
        private val exportLock = Any()
    }
}
