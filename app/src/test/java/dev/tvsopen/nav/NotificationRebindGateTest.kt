package dev.tvsopen.nav
import org.junit.Assert.*
import org.junit.Test

class NotificationRebindGateTest {
    @Test fun requestsOnlyWhenGrantedAndUnbound() {
        val gate = NotificationRebindGate()
        assertFalse(gate.shouldRequest(false, false, 0))
        assertFalse(gate.shouldRequest(true, true, 0))
        assertTrue(gate.shouldRequest(true, false, 0))
    }
    @Test fun throttlesThenAllowsRecoveryAndResetsOnBinding() {
        val gate = NotificationRebindGate()
        assertTrue(gate.shouldRequest(true, false, 0))
        assertFalse(gate.shouldRequest(true, false, 9999))
        assertTrue(gate.shouldRequest(true, false, 10000))
        gate.onConnected()
        assertTrue(gate.shouldRequest(true, false, 10001))
    }
}
