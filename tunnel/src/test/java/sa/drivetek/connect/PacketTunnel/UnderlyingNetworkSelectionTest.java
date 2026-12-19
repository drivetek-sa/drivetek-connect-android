package sa.drivetek.connect.PacketTunnel;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static sa.drivetek.connect.PacketTunnel.SystemDnsMonitor.NetworkChange.LOST;
import static sa.drivetek.connect.PacketTunnel.SystemDnsMonitor.NetworkChange.REPLACED;
import static sa.drivetek.connect.PacketTunnel.SystemDnsMonitor.NetworkChange.UNCHANGED;

public class UnderlyingNetworkSelectionTest {
    @Test
    public void firstNetworkAndRepeatedCallbacksDoNotRebind() {
        var selection = new SystemDnsMonitor.NetworkSelection<Integer>();
        assertEquals(UNCHANGED, selection.update(null));
        assertEquals(UNCHANGED, selection.update(1));
        assertEquals(UNCHANGED, selection.update(1));
    }

    @Test
    public void newNetworkRebindsOnceEvenWithoutADnsChange() {
        var selection = new SystemDnsMonitor.NetworkSelection<Integer>();
        selection.update(1);
        assertEquals(REPLACED, selection.update(2));
        assertEquals(UNCHANGED, selection.update(2));
    }

    @Test
    public void lossCancelsPendingRebindAndRecoveryCanReuseTheSameNetwork() {
        var selection = new SystemDnsMonitor.NetworkSelection<Integer>();
        selection.update(1);
        assertEquals(LOST, selection.update(null));
        assertEquals(UNCHANGED, selection.update(null));
        assertEquals(REPLACED, selection.update(1));
    }
}
