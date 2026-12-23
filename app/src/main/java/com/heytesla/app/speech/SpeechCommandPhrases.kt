package com.heytesla.app.speech

/** 표시·정확 문법·디코더가 같은 불변 문구에서 파생된다. 설정 입력은 아직 받지 않는다. */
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
}
