package app.ezcall.android

import app.ezcall.android.GatewaySetupCapabilities.NextAction
import app.ezcall.android.GatewaySetupCapabilities.SimState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewaySetupCapabilitiesTest {
    private val ready = GatewaySetupCapabilities(true, true, true, true, SimState.READY, false)

    @Test fun bluetoothPrerequisitesPrecedePairing() {
        assertEquals(NextAction.UNSUPPORTED_BLUETOOTH, ready.copy(supportsBleAdvertising = false).nextAction)
        assertEquals(NextAction.REQUEST_NEARBY, ready.copy(bluetoothPermissionGranted = false, bluetoothEnabled = false).nextAction)
        assertEquals(NextAction.ENABLE_BLUETOOTH, ready.copy(bluetoothEnabled = false).nextAction)
        assertEquals(NextAction.PAIR, ready.nextAction)
    }

    @Test fun authenticatedConnectionLetsUsersChooseSharingWithoutAudio() {
        assertEquals(NextAction.CHOOSE_SHARING, ready.copy(authenticatedReceiverConnected = true).nextAction)
    }

    @Test fun missingOrUnknownSimDoesNotPreventPairing() {
        for (state in listOf(SimState.UNKNOWN, SimState.UNAVAILABLE)) {
            val snapshot = ready.copy(simState = state)
            assertFalse(snapshot.cellularAvailable)
            assertEquals(NextAction.PAIR, snapshot.nextAction)
        }
        assertFalse(ready.copy(supportsTelephony = false).cellularAvailable)
        assertTrue(ready.cellularAvailable)
    }
}
