package com.heytesla.app.ui

import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.heytesla.app.DiagnosticRuntime
import com.heytesla.app.ServiceActivationPreference
import com.heytesla.app.fleet.FleetAuthStatus
import com.heytesla.app.fleet.FleetConfigStatus
import com.heytesla.app.fleet.FleetStage
import com.heytesla.app.fleet.FleetState
import com.heytesla.app.proximity.ProximityStage
import com.heytesla.app.proximity.ProximityState
import com.heytesla.app.speech.product.ProductVoiceStage
import com.heytesla.app.speech.product.ProductVoiceState
import com.heytesla.app.vehicle.key.VehicleVinStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** 홈의 사용자 의도와 실행 실패를 구분하고 실제 격리 runtime의 OFF 영속화를 검사한다. */
@RunWith(AndroidJUnit4::class)
class VehicleServiceUiDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val automation get() = instrumentation.uiAutomation

    @Test
    fun failedRestorationCannotPreventPersistedOff() {
        val host = VehicleVinUiTestHost(initiallyEnabledService = true)
        host.launch()
        try {
            host.await { host.runtime.state.value.vehicleVin.status == VehicleVinStatus.NOT_REGISTERED }
            instrumentation.runOnMainSync { host.runtime.restoreServiceIfEnabled() }
            host.await { host.state.value.serviceEnabled && host.state.value.serviceStopReason != null }
            val service = awaitServiceSwitch()
            assertTrue(service.isChecked)
            assertTrue(service.isEnabled)
            assertTrue(service.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            host.await { !host.runtime.state.value.serviceEnabled }
            assertFalse(ServiceActivationPreference(context, host.servicePreferenceName).enabled())
            instrumentation.runOnMainSync { assertNoActiveWork(host.runtime) }
            assertEquals(0, host.startCount)
        } finally {
            host.close()
        }
    }

    @Test
    fun relayAtLargeFontDistinguishesVoiceAndFleetAckWithoutRunningService() {
        val host = VehicleVinUiTestHost(isolatedVinStore = true, fontScale = 1.6f)
        host.launch()
        try {
            awaitNode { it.contentDescription?.toString() == "프렁크, 비활성" }
            instrumentation.runOnMainSync {
                host.state.value = host.state.value.copy(
                    serviceEnabled = true,
                    serviceActive = true,
                    notificationListenerGranted = true,
                    notificationPermission = true,
                    assistant = true,
                    microphonePermission = true,
                    productVoiceConsent = true,
                    proximity = ProximityState(stage = ProximityStage.NEAR, notificationListenerConnected = true),
                    fleet = FleetState(
                        configStatus = FleetConfigStatus.READY,
                        authStatus = FleetAuthStatus.SIGNED_IN,
                        stage = FleetStage.ACKNOWLEDGED,
                        frunkCommandSent = true,
                        frunkCommandAcknowledged = true,
                    ),
                    productVoice = ProductVoiceState(ProductVoiceStage.COMMAND_READY),
                )
            }
            awaitNode { it.contentDescription?.toString() == "프렁크, 차량 응답 확인, 열림 직접 확인 필요" }
            assertEquals(0, host.startCount)
        } finally {
            host.close()
        }
    }

    private fun assertNoActiveWork(runtime: DiagnosticRuntime) {
        assertFalse(runtime.state.value.serviceActive)
        assertEquals(null, runtime.policy.current)
        assertEquals(null, runtime.microphone)
    }

    private fun awaitServiceSwitch(): AccessibilityNodeInfo {
        var node = awaitNode { it.contentDescription?.toString() == "서비스 사용" }
        while (!node.isCheckable && node.parent != null) node = node.parent
        assertTrue(node.isCheckable)
        return node
    }

    private fun awaitNode(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
        instrumentation.waitForIdleSync()
        val deadline = android.os.SystemClock.elapsedRealtime() + 5_000
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            instrumentation.waitForIdleSync()
            automation.clearCache()
            fun walk(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (node == null) return null
                if (node.packageName?.toString() == context.packageName && predicate(node)) return node
                for (i in 0 until node.childCount) walk(node.getChild(i))?.let { return it }
                return null
            }
            walk(automation.rootInActiveWindow)?.let { return it }
            android.os.SystemClock.sleep(25)
        }
        throw AssertionError("접근성 노드를 찾을 수 없습니다")
    }
}
