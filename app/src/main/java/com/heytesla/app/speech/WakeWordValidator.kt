package com.heytesla.app.speech

import java.io.InputStream
import java.io.Reader
import java.security.DigestInputStream
import java.security.MessageDigest

internal class WakeWordValidator private constructor(
    private val root: Node,
    private val unknownId: Int,
    private val tokenCount: Int,
) {
    private val commandSupported = isEncodable(SpeechCommandPhrases.displayCommand)

    fun error(raw: String): String? {
        val normalized = normalize(raw)
        return normalizedFormatError(normalized) ?: when {
            !commandSupported -> "음성 모델이 고정 명령을 지원하지 않아 호출어를 설정할 수 없어요."
            normalized.isNotEmpty() && !isEncodable(normalized) ->
                "음성 모델이 이 호출어를 지원하지 않아요. 다른 호출어를 입력해 주세요."
            else -> null
        }
    }

    private fun isEncodable(phrase: String): Boolean {
        if (phrase.isEmpty()) return false
        // sherpa EncodeHotwords는 각 공백 구분 단어마다 인코더를 새로 호출한다.
        return phrase.split(' ').all { word -> word.isNotEmpty() && encodableWord("$BOUNDARY$word") }
    }

    private fun encodableWord(text: String): Boolean {
        val scores = FloatArray(text.length + 1)
        val ends = IntArray(text.length)
        val ids = IntArray(text.length) { unknownId }
        // Sherpa의 simple-sentencepiece v0.7은 뒤에서부터 점수를 더하고, 동점이면 짧은 조각을 고른다.
        // 매치가 없으면 0점의 <unk>로 남는다. 그 경로가 선택되어도 대체 경로로 재시도하지 않는다.
        for (start in text.lastIndex downTo 0) {
            var bestScore = Float.NEGATIVE_INFINITY
            var node = root
            for (index in start..text.lastIndex) {
                node = node.children?.get(text[index]) ?: break
                val piece = node.piece ?: continue
                val end = index + 1
                val score = piece.score + scores[end]
                if (score > bestScore) {
                    bestScore = score
                    ends[start] = end
                    ids[start] = piece.id
                }
            }
            if (ends[start] != 0) scores[start] = bestScore
        }
        var start = 0
        while (start < text.length) {
            val id = ids[start]
            if (id == unknownId || id !in 0 until tokenCount) return false
            start = ends[start]
        }
        return true
    }

    private class Node {
        var children: MutableMap<Char, Node>? = null
        var piece: Piece? = null

        fun insert(text: String, piece: Piece) {
            var node = this
            for (char in text) {
                val children = node.children ?: HashMap<Char, Node>().also { node.children = it }
                node = children.getOrPut(char, ::Node)
            }
            node.piece = piece
        }
    }

    private class Piece(val id: Int, val score: Float)

    companion object {
        private const val BOUNDARY = '▁'
        private const val UNK = "<unk>"
        // Zipformer-ko 모델 NOTICE에 명시된 배포 에셋의 해시.
        private const val VOCAB_SHA256 = "4dbdff57db7b1e00e8feba8637dec4d2606221f614ce44336c04fd20b07f4c0f"
        private const val TOKENS_SHA256 = "016bdf0965029263b7ad01b742366ee542ef0bef38261510e8176ff6f2e9e668"
        private const val HEX = "0123456789abcdef"
        private val decimal = Regex("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?")
        private val reservedWords = listOf("취소", "열지마", "프렁크", "트렁크", "열어줘")

        /** 배포용 두 파일의 내용과 모델 토큰 ID를 확인한다. 스트림은 호출자가 닫는다. */
        fun loadBundled(vocab: InputStream, tokens: InputStream): WakeWordValidator {
            val vocabStream = DigestInputStream(vocab, MessageDigest.getInstance("SHA-256"))
            val tokensStream = DigestInputStream(tokens, MessageDigest.getInstance("SHA-256"))
            val validator = load(vocabStream.reader(Charsets.UTF_8), tokensStream.reader(Charsets.UTF_8))
            require(vocabStream.messageDigest.matches(VOCAB_SHA256)) { "bpe.vocab does not match zipformer-ko" }
            require(tokensStream.messageDigest.matches(TOKENS_SHA256)) { "tokens.txt does not match zipformer-ko" }
            return validator
        }

        /** 구조와 ID를 확인하고 소형 테스트 어휘도 허용한다. Reader는 호출자가 닫는다. */
        fun load(vocab: Reader, tokens: Reader): WakeWordValidator {
            val tokenIds = HashMap<String, Int>()
            val tokenReader = tokens.buffered()
            while (true) {
                val line = tokenReader.readLine() ?: break
                val split = valueSeparator(line)
                val value = line.valueAfter(split)
                val id = value.toIntOrNull()
                require(id != null && id >= 0 && value.all { it in '0'..'9' }) { "Invalid tokens.txt ID" }
                require(tokenIds.put(line.substring(0, split), id) == null) { "Duplicate tokens.txt piece" }
            }
            val unknownId = requireNotNull(tokenIds[UNK]) { "Missing unknown token" }
            val root = Node()
            val vocabReader = vocab.buffered()
            var index = 0
            while (true) {
                val line = vocabReader.readLine() ?: break
                val split = valueSeparator(line)
                val piece = line.substring(0, split)
                val value = line.valueAfter(split)
                val score = value.toFloatOrNull()
                require(score != null && score.isFinite() && decimal.matches(value)) { "Invalid bpe.vocab score" }
                // Native encoder는 행 번호를 ID로 쓴다. 교집합만으로 검증하면 누락/위조에 열려 있다.
                require(tokenIds.remove(piece) == index) { "bpe.vocab piece or ID mismatch" }
                if (piece.all { it == BOUNDARY || it in '가'..'힣' }) root.insert(piece, Piece(index, score))
                index++
            }
            require(tokenIds.isEmpty()) { "Incomplete bpe.vocab" }
            return WakeWordValidator(root, unknownId, index)
        }

        fun normalize(raw: String): String {
            val first = raw.indexOfFirst { it != ' ' }
            if (first == -1) return ""
            val last = raw.indexOfLast { it != ' ' }
            for (index in first until last) {
                if (raw[index] == ' ' && raw[index + 1] == ' ') {
                    return buildString(last - first + 1) {
                        append(raw, first, index + 1)
                        for (tail in index + 1..last) {
                            if (raw[tail] != ' ' || raw[tail - 1] != ' ') append(raw[tail])
                        }
                    }
                }
            }
            return if (first == 0 && last == raw.lastIndex) raw else raw.substring(first, last + 1)
        }

        fun formatError(raw: String): String? = normalizedFormatError(normalize(raw))

        private fun normalizedFormatError(normalized: String): String? {
            if (normalized.isEmpty()) return null
            var syllables = 0
            for (char in normalized) {
                when (char) {
                    in '가'..'힣' -> syllables++
                    ' ' -> Unit
                    else -> return "호출어에는 완성된 한글과 일반 공백만 사용할 수 있어요."
                }
            }
            if (syllables !in 4..12) return "호출어는 공백을 빼고 한글 4~12음절로 입력해 주세요."
            val joined = if (' ' in normalized) normalized.replace(" ", "") else normalized
            if (reservedWords.any { it in joined }) return "호출어에 취소나 차량 제어 명령을 넣을 수 없어요."
            return null
        }

        private fun valueSeparator(line: String): Int {
            val split = line.indexOfFirst { it == ' ' || it == '\t' }
            require(split > 0) { "Expected a piece and value" }
            return split
        }

        private fun String.valueAfter(separator: Int): String {
            var index = separator + 1
            while (index < length && (this[index] == ' ' || this[index] == '\t')) index++
            return substring(index)
        }

        private fun MessageDigest.matches(expected: String): Boolean = digest().withIndex().all { (index, byte) ->
            val value = byte.toInt() and 0xff
            HEX[value ushr 4] == expected[index * 2] && HEX[value and 0xf] == expected[index * 2 + 1]
        }
    }
}
