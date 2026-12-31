package com.heytesla.app.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File

class WakeWordValidatorTest {
    @Test fun onlyAsciiSpacesAreNormalized() {
        assertEquals("가나 다라", WakeWordValidator.normalize("  가나   다라  "))
        assertEquals("", WakeWordValidator.normalize("    "))
        assertEquals("\t가나 \n 다라\u00a0", WakeWordValidator.normalize("  \t가나  \n  다라\u00a0  "))

        val validator = validator("▁가나" to -1f, "▁다라" to -1f)
        assertNull(validator.error(" 가나  다라 "))
        for (invalid in listOf(
            "가나\t다라", "가나\n다라", "가나\r다라", "가나/다라", "가나!다라", "가나:다라",
            "가나\u00a0다라", "가나\u200b다라", "가나\u3000다라", "가나▁다라", "\n가나 다라",
            "가나 다라\t", "가나 다라Tesla", "가나 다라2", "가나 다라車", "가나 다라ㄱ", "가나 다라가",
        )) {
            assertNotNull(WakeWordValidator.formatError(invalid))
            assertNotNull(validator.error(invalid))
        }
    }

    @Test fun lengthCountsOnlyCompleteSyllables() {
        val validator = validator("▁가" to -1f, "가" to -1f)
        assertNull(validator.error(""))
        assertNull(validator.error("  "))
        assertNotNull(validator.error("가 가 가"))
        assertNull(validator.error("가 가 가 가"))
        assertNull(validator.error(List(12) { "가" }.joinToString("  ")))
        assertNotNull(validator.error("가".repeat(13)))
        assertNull(WakeWordValidator.formatError("가힣가힣"))
    }

    @Test fun reservedWordsAreBlockedEvenWhenSplitBySpaces() {
        for (word in listOf("취소", "열지마", "프렁크", "트렁크", "열어줘")) {
            assertNotNull(WakeWordValidator.formatError("아${word}야"))
            assertNotNull(WakeWordValidator.formatError("아 ${word.toList().joinToString("  ")} 야"))
        }
        assertNull(WakeWordValidator.formatError("아 소 취 야"))
    }

    @Test fun initialAndInteriorWordBoundariesMustBeEncoded() {
        val validator = validator("▁가나" to -1f, "다라" to -1f)
        assertNull(validator.error("가나다라"))
        assertNotNull(validator.error("가나 다라"))
        assertNotNull(validator.error("다라가나"))

        val spaced = validator("▁가나" to -1f, "▁다라" to -1f)
        assertNull(spaced.error("가나 다라"))
        assertNotNull(spaced.error("가나다라"))
        assertNotNull(validator("▁가나▁다라" to -1f).error("가나 다라"))
    }

    @Test fun bestWholePathCanBeatTheLocallyBestOrLongestPiece() {
        val validator = validator("▁가나" to -0.25f, "다" to -3f, "▁가" to -1f, "나다라" to -1f)
        // The longer, locally better prefix eventually hits an unknown, but scores below the full path.
        assertNull(validator.error("가나다라"))
        assertNotNull(validator.error("가나다힣"))
    }

    @Test fun winningUnknownRouteIsNotReplacedByALowerScoringKnownRoute() {
        val validator = validator("▁가나" to -0.25f, "▁가" to -1f, "나다라" to -1f)
        assertNotNull(validator.error("가나다라"))
    }

    @Test fun nativeScoreTieChoosesTheShorterPieceEvenWhenItsSuffixIsUnknown() {
        val validator = validator("▁가" to -2f, "▁가나다라" to -2f)
        assertNotNull(validator.error("가나다라"))
    }

    @Test fun wakeWordCannotPassWhenFixedCommandTakesAnUnknownRoute() {
        val valid = vocabulary("▁가나다라" to -1f)
        val broken = valid + ("▁프렁" to -0.25f)
        assertNull(load(valid).error("가나다라"))
        assertNull(WakeWordValidator.formatError("가나다라"))
        assertNotNull(load(broken).error("가나다라"))
        assertNotNull(load(broken).error(""))
        assertNotNull(load(valid.filterNot { it.first == "▁열어줘" }).error("가나다라"))
    }

    @Test fun malformedMismatchedAndIncompleteVocabularyIsRejected() {
        val pieces = vocabulary("▁가나다라" to -1f, "미사용" to -2f)
        val vocab = vocabText(pieces)
        val tokens = tokensText(pieces)
        for ((badVocab, badTokens) in listOf(
            vocabText(pieces.dropLast(1)) to tokens,
            vocab to tokensText(pieces.dropLast(1)),
            vocab.replace("미사용", "가짜조각") to tokens,
            vocab.replace("미사용", "▁가나다라") to tokens,
            vocab.replace("-2.0", "NaN") to tokens,
            vocab.replace("-2.0", "1e40") to tokens,
            vocab to tokens.replace("미사용 4", "미사용 -1"),
            vocab to tokens.replace("미사용 4", "미사용 90"),
            vocab to tokens.replace("미사용 4", "미사용 3"),
            vocab to tokens.replace("미사용 4", "▁가나다라 4"),
            vocab to tokens.replace("▁가나다라 3", "▁가나다라 4").replace("미사용 4", "미사용 3"),
            "" to "",
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                WakeWordValidator.load(badVocab.reader(), badTokens.reader())
            }
        }
    }

    @Test fun bundledZipformerSupportsTheDefaultWakeWordAndFixedCommand() {
        val model = modelDirectory()
        val validator = model.resolve("bpe.vocab").inputStream().use { vocab ->
            model.resolve("tokens.txt").inputStream().use { tokens ->
                WakeWordValidator.loadBundled(vocab, tokens)
            }
        }
        assertNull(validator.error(SpeechCommandPhrases.displayWakeWord))
        assertNull(validator.error("  가나  다라  "))
        assertNull(validator.error("안녕 자동차"))
        assertNotNull(validator.error("가나다힣"))
        assertNotNull(validator.error(SpeechCommandPhrases.displayCommand))
    }

    @Test fun bundledVocabularyRejectsForgedScoresEvenWithCorrectIdMapping() {
        val model = modelDirectory()
        val forgedVocab = model.resolve("bpe.vocab").readText().replaceFirst("<blk>\t0.0", "<blk>\t-1.0")
        val validator = model.resolve("tokens.txt").reader().use { tokens ->
            WakeWordValidator.load(forgedVocab.reader(), tokens)
        }
        assertNull(validator.error(SpeechCommandPhrases.displayWakeWord))
        forgedVocab.byteInputStream().use { vocab ->
            model.resolve("tokens.txt").inputStream().use { tokens ->
                assertThrows(IllegalArgumentException::class.java) { WakeWordValidator.loadBundled(vocab, tokens) }
            }
        }
    }

    private fun modelDirectory(): File {
        val relative = ".local-models/sherpa-assets/zipformer-ko"
        val directory = listOf(File(relative), File("..", relative)).firstOrNull { it.isDirectory }
        return requireNotNull(directory)
    }

    private fun validator(vararg pieces: Pair<String, Float>): WakeWordValidator = load(vocabulary(*pieces))

    private fun load(pieces: List<Pair<String, Float>>): WakeWordValidator =
        WakeWordValidator.load(vocabText(pieces).reader(), tokensText(pieces).reader())

    private fun vocabulary(vararg pieces: Pair<String, Float>): List<Pair<String, Float>> =
        listOf("<unk>" to 0f, "▁프렁크" to -1f, "▁열어줘" to -1f) + pieces

    private fun vocabText(pieces: List<Pair<String, Float>>): String =
        pieces.joinToString("\n") { (piece, score) -> "$piece\t$score" }

    private fun tokensText(pieces: List<Pair<String, Float>>): String =
        pieces.mapIndexed { id, (piece, _) -> "$piece $id" }.joinToString("\n")
}
