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

    @Test fun naturalOpeningRequiresWholeSentenceAndConfiguredWake() {
        val accepted = SpeechCommandDecision.FRUNK_OPEN_CANDIDATE
        for (prefix in listOf("", "어", "아", "음", "저", "자", "야", "응", "어 음")) {
            for (modifier in listOf("", "를", "좀", "를 좀", "한 번")) {
                for (ending in listOf("열어줘", "열어줘요", "열어주세요", "열어주라", "열어", "열어라", "열자")) {
                    val command = "프렁크 $modifier $ending!"
                    assertEquals(accepted, SpeechCommandParser.decide("$prefix, $command"))
                    assertEquals(accepted, SpeechCommandParser.decide("$prefix 헤이 테슬라 $command", SpeechTrialPhrases))
                    assertNotEquals(accepted, SpeechCommandParser.decide("$prefix $command", SpeechTrialPhrases))
                }
            }
        }
        for (marker in listOf("아니", "취소", "말고", "열지", "닫", "잠깐", "그만", "안돼", "안되", "마",
            "트렁크", "충전구", "열려", "열렸", "열었", "까", "니", "나요", "는데", "라고", "했", "?", "？")) {
            assertNotEquals(accepted, SpeechCommandParser.decide("프렁크 열어줘 $marker"))
            val wake = SpeechCommandPhrases.copy(displayWakeWord = "안녕${marker}자동차")
            assertNotEquals(accepted, SpeechCommandParser.decide(wake.displaySentence, wake))
        }
    }

    @Test fun onlyListedFrunkVariantsCanBeOpeningCandidates() {
        val accepted = SpeechCommandDecision.FRUNK_OPEN_CANDIDATE
        for (text in listOf("프렁크 열어", "프렁크 열어줘", "브렁크 열어줘", "후렁크 열어",
            "프랑크 열어줘", "프렁코 열어줘")) {
            assertEquals(text, accepted, SpeechCommandParser.decide(text))
        }
        for (text in listOf("트렁크 열어줘", "트렁크 열어", "충전구 열어줘", "브렁크 열지마",
            "프렁크 열렸어", "프렁코 열어줘 아니", "후렁크 열어?")) {
            assertNotEquals(text, accepted, SpeechCommandParser.decide(text))
        }
    }

    @Test fun withoutWakeRejectsUnrelatedOrIncompleteSpeech() {
        assertEquals(SpeechCommandDecision.FRUNK_OPEN_CANDIDATE, SpeechCommandParser.decide("프렁크열어줘"))
        assertEquals(SpeechCommandDecision.COMMAND_CANCELED, SpeechCommandParser.decide("프렁크 열지 마"))
        assertEquals(SpeechCommandDecision.COMMAND_MISSING, SpeechCommandParser.decide(""))
        for (text in listOf("트렁크 열어줘", "프렁크 열어줘 아니", "어어어 프렁크 열어줘", "아까 프렁크 열어줘",
            "헤이 테슬라 프렁크 열어줘", "잡음 프렁크 열어줘")) {
            assertEquals(SpeechCommandDecision.COMMAND_UNSUPPORTED, SpeechCommandParser.decide(text))
        }
    }

    @Test fun overLengthSentenceHasNoDecision() {
        val tooLong = "가".repeat(SpeechCommandParser.MAX_NORMALIZED_LENGTH + 1)
        assertNull(SpeechCommandParser.decide(tooLong))
    }
}
