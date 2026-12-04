package dev.tvsopen.transport

import dev.tvsopen.protocol.VehicleModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RideConnectionPolicyTest {

    private val address = "AA:BB:CC:DD:EE:FF"
    private val model = VehicleModel.JUPITER_110

    @Test
    fun sameVehicleWhileConnectingIsIgnored() {
        assertTrue(
            RideConnectionPolicy.isDuplicateActiveConnection(
                address, model, ConnectionState.CONNECTING, address, model,
            ),
        )
    }

    @Test
    fun sameVehicleWhileConnectedIsIgnored() {
        assertTrue(
            RideConnectionPolicy.isDuplicateActiveConnection(
                address, model, ConnectionState.CONNECTED, address, model,
            ),
        )
    }

    @Test
    fun sameVehicleWhileScanningIsIgnored() {
        assertTrue(
            RideConnectionPolicy.isDuplicateActiveConnection(
                address, model, ConnectionState.SCANNING, address, model,
            ),
        )
    }

    @Test
    fun disconnectedVehicleCanReconnect() {
        assertFalse(
            RideConnectionPolicy.isDuplicateActiveConnection(
                address, model, ConnectionState.DISCONNECTED, address, model,
            ),
        )
    }

    @Test
    fun differentAddressCanReplaceActiveConnection() {
        assertFalse(
            RideConnectionPolicy.isDuplicateActiveConnection(
                address, model, ConnectionState.CONNECTED, "11:22:33:44:55:66", model,
            ),
        )
    }

    @Test
    fun differentModelCanReplaceActiveConnection() {
        assertFalse(
            RideConnectionPolicy.isDuplicateActiveConnection(
                address, model, ConnectionState.CONNECTED, address, VehicleModel.JUPITER_125,
            ),
        )
    }

    @Test
    fun addressComparisonIsCaseInsensitive() {
        assertTrue(
            RideConnectionPolicy.isDuplicateActiveConnection(
                address.lowercase(), model, ConnectionState.CONNECTING, address, model,
            ),
        )
    }

    @Test
    fun preservesFastIgnitionRecoveryThenBacksOff() {
        assertEquals(listOf(5_000L, 10_000L, 20_000L, 40_000L), (0..3).map(RideConnectionPolicy::reconnectDelayMs))
        assertEquals(60_000L, RideConnectionPolicy.reconnectDelayMs(4))
        assertEquals(60_000L, RideConnectionPolicy.reconnectDelayMs(9))
        assertEquals(180_000L, RideConnectionPolicy.reconnectDelayMs(10))
        assertEquals(180_000L, RideConnectionPolicy.reconnectDelayMs(1000))
    }

    @Test
    fun onlyOneServiceDiscoveryRetry() {
        assertFalse(RideConnectionPolicy.canRetryDiscovery(0))
        assertTrue(RideConnectionPolicy.canRetryDiscovery(1))
        assertFalse(RideConnectionPolicy.canRetryDiscovery(2))
        assertFalse(RideConnectionPolicy.canRetryDiscovery(100))
    }

    @Test
    fun pendingReplacementCountsAsConnecting() {
        assertEquals(ConnectionState.CONNECTING, RideConnectionPolicy.effectiveState(ConnectionState.DISCONNECTED, true))
        assertEquals(ConnectionState.DISCONNECTED, RideConnectionPolicy.effectiveState(ConnectionState.DISCONNECTED, false))
        assertEquals(ConnectionState.CONNECTED, RideConnectionPolicy.effectiveState(ConnectionState.CONNECTED, true))
        assertTrue(RideConnectionPolicy.isDuplicateActiveConnection(
            address, model, RideConnectionPolicy.effectiveState(ConnectionState.DISCONNECTED, true), address, model
        ))
    }
}
