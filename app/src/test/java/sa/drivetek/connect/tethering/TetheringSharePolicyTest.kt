package sa.drivetek.connect.tethering

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sa.drivetek.connect.util.TunnelState

class TetheringSharePolicyTest {
    private val connected = TunnelState(
        isServiceRunning = true,
        isSocketConnected = true,
        isRegistered = true,
        isNetworkSettingsApplied = true,
        hasConnectedPeer = true,
        isConnecting = false,
    )

    @Test
    fun attachesOnlyWhileTheTunnelIsFullyConnected() {
        assertTrue(TetheringSharePolicy.shouldAttach(true, connected))
    }

    @Test
    fun neverAttachesWhileDisabled() {
        assertFalse(TetheringSharePolicy.shouldAttach(false, connected))
    }

    @Test
    fun detachesWhenTheTunnelIsConnecting() {
        val connecting = connected.copy(isConnecting = true)
        assertFalse(TetheringSharePolicy.shouldAttach(true, connecting))
    }

    @Test
    fun detachesWhenPeersOrRouteAreNotReady() {
        assertFalse(TetheringSharePolicy.shouldAttach(true, connected.copy(hasConnectedPeer = false)))
        assertFalse(TetheringSharePolicy.shouldAttach(true, connected.copy(isNetworkSettingsApplied = false)))
        assertFalse(TetheringSharePolicy.shouldAttach(true, connected.copy(isRegistered = false)))
        assertFalse(TetheringSharePolicy.shouldAttach(true, connected.copy(isSocketConnected = false)))
    }

    @Test
    fun detachesWhenTheServiceStops() {
        assertFalse(TetheringSharePolicy.shouldAttach(true, TunnelState()))
        assertFalse(TetheringSharePolicy.shouldAttach(true, connected.copy(isServiceRunning = false)))
    }
}
