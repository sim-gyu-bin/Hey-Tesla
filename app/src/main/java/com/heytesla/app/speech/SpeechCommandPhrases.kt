package com.heytesla.app.speech

/** 기본값 및 고정 합성 대조. 제품·마이크 시험은 회차 시작 때 확정한 문장을 사용한다. */
internal val SpeechCommandPhrases = SpeechCommandPhraseSet("헤이 테슬라", "프렁크 열어줘")

internal data class SpeechCommandPhraseSet(
    val displayWakeWord: String,
    val displayCommand: String,
) {
    val normalizedWakeWord = SpeechCommandParser.normalize(displayWakeWord)
    val normalizedCommand = SpeechCommandParser.normalize(displayCommand)
    val displaySentence = "$displayWakeWord $displayCommand"
    val normalizedSentence = normalizedWakeWord + normalizedCommand

    /** sherpa가 "/"를 줄바꿈으로 바꿔 호출어·명령 두 구간만 각각 부스트한다. */
    val sherpaHotwords = "$displayWakeWord/$displayCommand"
    override fun toString() = "SpeechCommandPhraseSet(redacted)"
}
