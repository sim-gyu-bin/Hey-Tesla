package com.heytesla.app.speech

import org.junit.Assert.*
import org.junit.Test

/**
 * 규칙 기반 문장 판정의 경계 동작을 검증한다.
 *
 * 여기서 나온 값은 진단 표시용이며 실제 차량 전송 판단이 아니다. 순수 JVM 코드라 계측 없이 돈다.
 */
class SpeechCommandDecisionTest {
    @Test fun customMicrophoneAndShadowAgreeButFixtureKeepsItsRecordedSentence() {
        val custom = SpeechCommandPhrases.copy(displayWakeWord = "안녕 자동차")
        for (mode in listOf(SpeechTrialMode.DIRECT_MIC, SpeechTrialMode.BUFFERED_PCM)) {
            val phrases = requireNotNull(mode.phrasesFor(custom))
            assertNull(mode.phrasesFor(null))
            assertEquals(SpeechCommandDecision.WAKE_MISSING, SpeechCommandParser.decide(SpeechCommandPhrases.displaySentence, phrases))
            assertEquals(SpeechCommandDecision.COMMAND_CANCELED, SpeechCommandParser.decide("안녕자동차 프렁크 열지 마", phrases))
            val shadow = ShadowTranscript("안녕자동차, 프렁크 열어 줘!", null, 0L, 1L).judged(phrases)
            assertEquals(true, shadow.matched)
            assertEquals(SpeechCommandDecision.FRUNK_OPEN_CANDIDATE, shadow.decision)
        }
        assertEquals("헤이 테슬라 프렁크 열어줘", SpeechTrialMode.TTS_PCM.phrasesFor(custom)?.displaySentence)
        assertNotEquals(custom, SpeechTrialMode.SILENT_PCM.phrasesFor(custom))
    }

    @Test fun punctuationAndWhitespaceDoNotChangeCommandDecision() {
        assertEquals(SpeechCommandDecision.FRUNK_OPEN_CANDIDATE,
            SpeechCommandParser.decide(" 프렁크, 열어 줘! "))
        assertEquals(SpeechCommandDecision.COMMAND_UNSUPPORTED,
            SpeechCommandParser.decide("프렁크 열어줘1"))
    }

    @Test fun optionalWakeWordRequiresTheFullConfiguredSentence() {
        val custom = SpeechTrialPhrases
        fun customDecision(text: String) = SpeechCommandParser.decide(text, custom)
        assertEquals(SpeechCommandDecision.FRUNK_OPEN_CANDIDATE, customDecision(custom.displaySentence))
        for (text in listOf("프렁크 열어줘", "해이테슬라 프렁크 열어줘", "오늘 헤이테슬라 프렁크 열어줘", "")) {
            assertEquals(SpeechCommandDecision.WAKE_MISSING, customDecision(text))
        }
        assertEquals(SpeechCommandDecision.COMMAND_MISSING, customDecision("헤이 테슬라 ..."))
    }

    @Test fun withoutWakeOnlyTheExactCommandPasses() {
        assertEquals(SpeechCommandDecision.FRUNK_OPEN_CANDIDATE, SpeechCommandParser.decide("프렁크열어줘"))
        assertEquals(SpeechCommandDecision.COMMAND_CANCELED, SpeechCommandParser.decide("프렁크 열지 마"))
        assertEquals(SpeechCommandDecision.COMMAND_MISSING, SpeechCommandParser.decide(""))
        for (text in listOf("트렁크 열어줘", "프렁크 열어줘 아니", "프렁크 열어줘요", "아까 프렁크 열어줘",
            "헤이 테슬라 프렁크 열어줘", "잡음 프렁크 열어줘")) {
            assertEquals(SpeechCommandDecision.COMMAND_UNSUPPORTED, SpeechCommandParser.decide(text))
        }
    }

    @Test fun overLengthSentenceHasNoDecision() {
        val tooLong = "가".repeat(SpeechCommandParser.MAX_NORMALIZED_LENGTH + 1)
        assertNull(SpeechCommandParser.decide(tooLong))
    }
}
