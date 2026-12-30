package com.heytesla.app.proximity

import android.app.ApplicationExitInfo
import com.heytesla.app.DiagnosticState
import com.heytesla.app.fleet.FleetAuthStatus
import com.heytesla.app.fleet.FleetConfigStatus
import com.heytesla.app.fleet.FleetState
import com.heytesla.app.serviceActivationRequiresExplicitStart
import com.heytesla.app.vehicle.key.VehicleVinState
import com.heytesla.app.vehicle.key.VehicleVinStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProximityGuardServiceTest {
    private val initial = DiagnosticState(serviceEnabled = true)
    private val vin = VehicleVinState(VehicleVinStatus.READY)
    private val fleet = FleetState(configStatus = FleetConfigStatus.READY, authStatus = FleetAuthStatus.SIGNED_IN)
    private val ready = initial.copy(vehicleVin = vin, fleet = fleet)

    @Test fun recentsRemovalAllowsRestoreButNewerUserProfileStopRequiresExplicitStart() {
        assertFalse(serviceActivationRequiresExplicitStart(ApplicationExitInfo.REASON_USER_REQUESTED, 201, 200))
        assertTrue(serviceActivationRequiresExplicitStart(ApplicationExitInfo.REASON_USER_STOPPED, 201, 200))
        assertTrue(serviceActivationRequiresExplicitStart(ApplicationExitInfo.REASON_USER_STOPPED, 200, 200))
        assertFalse(serviceActivationRequiresExplicitStart(ApplicationExitInfo.REASON_USER_STOPPED, 199, 200))
        assertFalse(serviceActivationRequiresExplicitStart(ApplicationExitInfo.REASON_LOW_MEMORY, 201, 200))
    }

    @Test fun stickyRestartRequiresSavedOnAndStopAlwaysWins() {
        assertEquals(GuardCommand.PROMOTE, guardCommand(null, enabled = true))
        assertEquals(GuardCommand.STOP, guardCommand(null, enabled = false))
        assertEquals(GuardCommand.USER_OFF, guardCommand(STOP_GUARD_ACTION, enabled = true))
        assertEquals(GuardCommand.USER_OFF, guardCommand(STOP_GUARD_ACTION, enabled = false))
    }

    @Test fun neitherRestoreOrderStartsEarlyOrDuplicatesPendingOrActiveGuard() {
        for (first in listOf(initial.copy(vehicleVin = vin), initial.copy(fleet = fleet))) {
            assertEquals(GuardRestoreAction.WAIT, guardRestoreAction(initial, null, false))
            assertEquals(GuardRestoreAction.WAIT, guardRestoreAction(first, null, false))
            assertEquals(GuardRestoreAction.START, guardRestoreAction(ready, null, false))
            assertEquals(GuardRestoreAction.WAIT, guardRestoreAction(ready, null, true))
            assertEquals(GuardRestoreAction.WAIT, guardRestoreAction(ready.copy(serviceActive = true), null, false))
        }
    }

    @Test fun offOrSuppressionBeforePostedRestorePreventsReactivation() {
        assertEquals(GuardRestoreAction.WAIT, guardRestoreAction(ready.copy(serviceEnabled = false), null, false))
        for (reason in listOf("USER_STOP", "SETTINGS_WRITE_FAILED", "SETTINGS_READ_FAILED")) {
            assertEquals(GuardRestoreAction.SUPPRESSED, guardRestoreAction(ready, reason, false))
        }
    }
}
