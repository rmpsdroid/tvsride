package dev.tvsopen.transport
import org.junit.Assert.*
import org.junit.Test

class GattWritePolicyTest {
    @Test fun responseOnlyUsesResponse() = assertEquals(GattWriteMode.RESPONSE, GattWritePolicy.mode(0x08))
    @Test fun preservesNoResponseWhereSupported() {
        assertEquals(GattWriteMode.NO_RESPONSE, GattWritePolicy.mode(0x04))
        assertEquals(GattWriteMode.NO_RESPONSE, GattWritePolicy.mode(0x0C))
    }
    @Test fun readAndNotifyAreNotWriteModes() {
        assertNull(GattWritePolicy.mode(0x12))
        assertNull(GattWritePolicy.mode(0))
    }
}
