package com.heytesla.app.proximity

import android.bluetooth.BluetoothClass.Device
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProximityCoordinatorTest {
    @Test fun onlyConnectedCarProfilesEndAnApproach() {
        for (action in listOf(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED, BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)) {
            fun matches(type: Int?, name: String?) =
                isCarAudioConnection(action, BluetoothProfile.STATE_CONNECTED, type, name)
            assertTrue(matches(Device.AUDIO_VIDEO_CAR_AUDIO, null))
            assertTrue(matches(null, "my TESLA"))
            assertFalse(matches(Device.AUDIO_VIDEO_WEARABLE_HEADSET, "Galaxy Buds"))
            assertFalse(matches(Device.AUDIO_VIDEO_HEADPHONES, "Tesla headphones"))
            assertFalse(matches(Device.WEARABLE_WRIST_WATCH, "Tesla watch"))
            assertFalse(isCarAudioConnection(action, BluetoothProfile.STATE_DISCONNECTED, Device.AUDIO_VIDEO_CAR_AUDIO, null))
        }
        assertFalse(isCarAudioConnection("acl", BluetoothProfile.STATE_CONNECTED, Device.AUDIO_VIDEO_CAR_AUDIO, "Tesla"))
    }

    @Test fun carModeOrLostObservationStopsListeningAndInvalidatesPendingEntry() {
        val coordinator = ProximityCoordinator()
        coordinator.arm()
        val signal = ProximitySignal(ProximitySignalSource.TESLA_NOTIFICATION, ProximitySignalKind.CONNECTED,
            1000, ProximityConfidence.PRIMARY)
        val first = coordinator.onSignal(signal, true) as ProximityAction.ScheduleDebounce
        coordinator.endObservation(1200, "CAR_BOARDED")
        assertEquals(ProximityAction.None, coordinator.onSignal(signal.copy(receivedElapsedMs = 2000), true))
        assertEquals(ProximityAction.None, coordinator.onDebounceElapsed(first.token, 2600))
        val next = coordinator.onSignal(signal.copy(receivedElapsedMs = 40000), true) as ProximityAction.ScheduleDebounce
        assertTrue(coordinator.onDebounceElapsed(next.token, 42000) is ProximityAction.Enter)
        val leave = coordinator.endObservation(43000, "CAR_BOARDED") as ProximityAction.Leave
        assertEquals("CAR_BOARDED", leave.reason)
        assertEquals(ProximityStage.COOLDOWN, coordinator.snapshot(true, 0).stage)
    }
    @Test
    fun notificationParserDetectsKoreanAndEnglishPhoneKeyEventsAndIgnoresOtherAlerts() {
        assertEquals(
            ProximitySignalKind.CONNECTED,
            TeslaNotificationParser.parse(
                TeslaNotificationParser.TESLA_PACKAGE,
                "Model Y",
                "폰 키 연결됨",
                null,
                "phone_key_status",
                ongoing = true,
            ),
        )
        assertEquals(
            ProximitySignalKind.CONNECTED,
            TeslaNotificationParser.parse(
                TeslaNotificationParser.TESLA_PACKAGE,
                "Phone Key",
                "Connected",
                null,
                "ble_status",
                ongoing = true,
            ),
        )
        assertEquals(
            ProximitySignalKind.DISCONNECTED,
            TeslaNotificationParser.parse(
                TeslaNotificationParser.TESLA_PACKAGE,
                "Model Y",
                "폰 키 연결 해제됨",
                null,
                "phone_key_status",
                ongoing = true,
            ),
        )
        assertEquals(
            ProximitySignalKind.DISCONNECTED,
            TeslaNotificationParser.parse(
                TeslaNotificationParser.TESLA_PACKAGE,
                "Phone Key",
                "Disconnected",
                null,
                "phone_key_status",
                ongoing = true,
            ),
        )
        assertEquals(
            ProximitySignalKind.DISCONNECTED,
            TeslaNotificationParser.parse(
                TeslaNotificationParser.TESLA_PACKAGE,
                "휴대폰 키",
                "연결 중 아님",
                null,
                "phone_key_status",
                ongoing = true,
            ),
        )
        // 충전·센트리·소프트웨어·타 앱 알림은 절대 근접으로 판정하지 않는다.
        assertNull(
            TeslaNotificationParser.parse(
                TeslaNotificationParser.TESLA_PACKAGE,
                "충전 완료",
                "슈퍼차저 연결됨",
                null,
                "charging",
                ongoing = false,
            ),
        )
        assertNull(
            TeslaNotificationParser.parse(
                TeslaNotificationParser.TESLA_PACKAGE,
                "Sentry Mode",
                "Alarm triggered",
                null,
                "sentry",
                ongoing = false,
            ),
        )
        assertNull(
            TeslaNotificationParser.parse(
                "com.example.other",
                "Phone Key",
                "Connected",
                null,
                "phone_key",
                ongoing = true,
            ),
        )
    }

    @Test
    fun gattInspectorMatchesOnlyTeslaBleNaming() {
        assertTrue(GattConnectionInspector.isLikelyTeslaBleName("S0123456789abcdefC"))
        assertTrue(GattConnectionInspector.isLikelyTeslaBleName("Tesla Model Y"))
        assertFalse(GattConnectionInspector.isLikelyTeslaBleName("Galaxy Watch6"))
        assertFalse(GattConnectionInspector.isLikelyTeslaBleName("AirPods Pro"))
        assertFalse(GattConnectionInspector.isLikelyTeslaBleName(null))
    }

    @Test
    fun debounceBlocksBriefPassByAndEntersOnlyAfterElapsedDelay() {
        val coordinator = ProximityCoordinator(debounceMs = 1_500L, cooldownMs = 30_000L)
        coordinator.arm()

        val scheduled = coordinator.onSignal(
            ProximitySignal(ProximitySignalSource.TESLA_NOTIFICATION, ProximitySignalKind.CONNECTED, 1_000L, ProximityConfidence.PRIMARY),
            listenerConnected = true,
        )
        assertTrue(scheduled is ProximityAction.ScheduleDebounce)
        val token = (scheduled as ProximityAction.ScheduleDebounce).token
        assertEquals(ProximityStage.DEBOUNCING, coordinator.stage)

        // 1초 만에 멀어지면 진입하지 않고 디바운스를 취소한다.
        val canceled = coordinator.onSignal(
            ProximitySignal(ProximitySignalSource.TESLA_NOTIFICATION, ProximitySignalKind.DISCONNECTED, 2_000L, ProximityConfidence.PRIMARY),
            listenerConnected = true,
        )
        assertEquals(ProximityAction.None, canceled)
        assertEquals(ProximityAction.None, coordinator.onDebounceElapsed(token, 3_000L))
        assertEquals(ProximityStage.IDLE, coordinator.stage)
    }

    @Test
    fun enterLeaveAndCooldownPreventDuplicateReentry() {
        val coordinator = ProximityCoordinator(debounceMs = 1_500L, cooldownMs = 30_000L)
        coordinator.arm()

        val first = coordinator.onSignal(
            ProximitySignal(ProximitySignalSource.TESLA_NOTIFICATION, ProximitySignalKind.CONNECTED, 10_000L, ProximityConfidence.PRIMARY),
            listenerConnected = true,
        ) as ProximityAction.ScheduleDebounce
        val entered = coordinator.onDebounceElapsed(first.token, 11_500L)
        assertEquals(ProximityAction.Enter(ProximitySignalSource.TESLA_NOTIFICATION), entered)
        assertEquals(ProximityStage.NEAR, coordinator.stage)

        // 중복 CONNECTED 무시
        assertEquals(
            ProximityAction.None,
            coordinator.onSignal(
                ProximitySignal(ProximitySignalSource.TESLA_NOTIFICATION, ProximitySignalKind.CONNECTED, 12_000L, ProximityConfidence.PRIMARY),
                listenerConnected = true,
            ),
        )

        // 이탈 시 Leave 발행 및 30초 쿨다운
        val left = coordinator.onSignal(
            ProximitySignal(ProximitySignalSource.TESLA_NOTIFICATION, ProximitySignalKind.DISCONNECTED, 20_000L, ProximityConfidence.PRIMARY),
            listenerConnected = true,
        )
        assertEquals(ProximityAction.Leave("PROXIMITY_DEPARTED"), left)
        assertEquals(ProximityStage.COOLDOWN, coordinator.stage)

        // 쿨다운 중 재접근 차단
        assertEquals(
            ProximityAction.None,
            coordinator.onSignal(
                ProximitySignal(ProximitySignalSource.TESLA_NOTIFICATION, ProximitySignalKind.CONNECTED, 35_000L, ProximityConfidence.PRIMARY),
                listenerConnected = true,
            ),
        )

        // 쿨다운 만료 후 재접근 허용
        val next = coordinator.onSignal(
            ProximitySignal(ProximitySignalSource.TESLA_NOTIFICATION, ProximitySignalKind.CONNECTED, 50_001L, ProximityConfidence.PRIMARY),
            listenerConnected = true,
        )
        assertTrue(next is ProximityAction.ScheduleDebounce)
    }

    @Test
    fun disarmClearsPendingStateAndRearmNeverReplaysPriorConnection() {
        val coordinator = ProximityCoordinator()
        coordinator.syncInitialPhoneKeyState(true)
        assertEquals(ProximityAction.None, coordinator.arm())
        assertEquals(ProximityStage.IDLE, coordinator.stage)

        val scheduled = coordinator.onSignal(
            ProximitySignal(ProximitySignalSource.TESLA_NOTIFICATION, ProximitySignalKind.CONNECTED, 1_000L, ProximityConfidence.PRIMARY),
            listenerConnected = true,
        ) as ProximityAction.ScheduleDebounce
        assertEquals(ProximityAction.None, coordinator.disarm("DISABLED"))
        assertEquals(ProximityAction.None, coordinator.onDebounceElapsed(scheduled.token, 5_000L))
        assertEquals(ProximityAction.None, coordinator.arm())
        assertEquals(ProximityStage.IDLE, coordinator.stage)
    }

    @Test
    fun secondaryAclDoesNotOverrideActiveNotificationListener() {
        val coordinator = ProximityCoordinator()
        coordinator.arm()
        val ignored = coordinator.onSignal(
            ProximitySignal(ProximitySignalSource.BT_ACL_LE, ProximitySignalKind.CONNECTED, 1_000L, ProximityConfidence.SECONDARY),
            listenerConnected = true,
        )
        assertEquals(ProximityAction.None, ignored)

        // 알림 리스너가 꺼진 환경에서는 보조 ACL LE가 동작한다.
        val fallback = coordinator.onSignal(
            ProximitySignal(ProximitySignalSource.BT_ACL_LE, ProximitySignalKind.CONNECTED, 2_000L, ProximityConfidence.SECONDARY),
            listenerConnected = false,
        )
        assertTrue(fallback is ProximityAction.ScheduleDebounce)
    }
}
