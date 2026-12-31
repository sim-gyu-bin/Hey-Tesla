package com.heytesla.app.proximity

import java.util.Locale

enum class ProximitySignalSource {
    TESLA_NOTIFICATION,
    BT_ACL_LE,
    GATT_SNAPSHOT,
}

enum class ProximitySignalKind {
    CONNECTED,
    DISCONNECTED,
}

enum class ProximityConfidence {
    PRIMARY,
    SECONDARY,
}

data class ProximitySignal(
    val source: ProximitySignalSource,
    val kind: ProximitySignalKind,
    val receivedElapsedMs: Long,
    val confidence: ProximityConfidence,
)

enum class ProximityStage {
    IDLE,
    DEBOUNCING,
    NEAR,
    COOLDOWN,
}

data class ProximityState(
    val stage: ProximityStage = ProximityStage.IDLE,
    val notificationListenerConnected: Boolean = false,
    val phoneKeyConnected: Boolean = false,
    val gattConnectedCount: Int = 0,
    val lastSource: ProximitySignalSource? = null,
    val reason: String? = null,
)

/**
 * Tesla 공식 앱(`com.teslamotors.tesla`) 알림에서 Phone Key 연결/해제만 비민감 분류한다.
 * 알림 제목·본문·차량명 원문은 저장하거나 로그에 남기지 않는다.
 */
object TeslaNotificationParser {
    const val TESLA_PACKAGE = "com.teslamotors.tesla"

    private val excludedKeywords = listOf(
        "charging", "charge", "supercharg", "sentry", "alarm", "software", "update",
        "climate", "cabin", "overheat", "window", "door left", "trunk left", "frunk left",
        "충전", "감시", "센트리", "경보", "소프트웨어", "업데이트", "공조", "실내", "과열", "창문",
    )

    private val phoneKeyContext = listOf(
        "phone key", "key", "폰 키", "휴대폰 키", "모바일 키", "차량 키", "키",
    )

    private val disconnectedTokens = listOf(
        "disconnected", "not connected", "unable to connect", "connection lost",
        "연결 해제", "연결 끊김", "연결 안 됨", "연결되지 않음", "연결 불가", "연결 중 아님",
    )

    private val connectedTokens = listOf(
        "connected", "연결됨", "연결되었습니다",
    )

    fun parse(
        packageName: String?,
        title: CharSequence?,
        text: CharSequence?,
        subText: CharSequence?,
        channelId: String?,
        ongoing: Boolean,
    ): ProximitySignalKind? {
        if (packageName != TESLA_PACKAGE) return null
        val combined = buildString {
            title?.let { append(it).append(' ') }
            text?.let { append(it).append(' ') }
            subText?.let { append(it).append(' ') }
        }.trim().lowercase(Locale.ROOT)
        if (combined.isEmpty()) return null

        val channel = channelId?.lowercase(Locale.ROOT).orEmpty()
        if (excludedKeywords.any { combined.contains(it) || channel.contains(it) }) {
            return null
        }

        val hasKeyContext = ongoing ||
            phoneKeyContext.any { combined.contains(it) } ||
            channel.contains("phone_key") ||
            channel.contains("phonekey") ||
            channel.contains("ble") ||
            channel.contains("key") ||
            channel.contains("status")
        if (!hasKeyContext) return null

        if (disconnectedTokens.any { combined.contains(it) }) {
            return ProximitySignalKind.DISCONNECTED
        }
        if (connectedTokens.any { combined.contains(it) }) {
            return ProximitySignalKind.CONNECTED
        }
        return null
    }
}
