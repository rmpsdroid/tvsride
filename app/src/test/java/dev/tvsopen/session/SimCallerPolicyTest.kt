package dev.tvsopen.session

import org.junit.Assert.*
import org.junit.Test

class SimCallerPolicyTest {
    private fun alert(number: String? = null, country: String? = null, name: String? = null) =
        ClusterAlert(ClusterAlert.Kind.CALL, name ?: "Incoming call", callerNumber = number,
            callerCountryCode = country, callerName = name)

    @Test fun nameOnlyUpdateRetainsNumberAndCountry() {
        val first = SimCallerPolicy.merge(null, alert("2025550147", "1", "Test"))
        val updated = SimCallerPolicy.merge(first, alert(name = "Test"))
        assertEquals("2025550147", updated.callerNumber)
        assertEquals("1", updated.callerCountryCode)
        assertEquals("Test", updated.callerName)
    }

    @Test fun newKnownNumberDoesNotInheritPreviousIdentity() {
        val first = SimCallerPolicy.merge(null, alert("2025550147", "1", "Test"))
        val updated = SimCallerPolicy.merge(first, alert("2025550199"))
        assertNull(updated.callerName)
        assertNull(updated.callerCountryCode)
    }

    @Test fun conflictingNameDoesNotInheritNumber() {
        val first = SimCallerPolicy.merge(null, alert("2025550147", "1", "Test"))
        assertNull(SimCallerPolicy.merge(first, alert(name = "Other")).callerNumber)
    }

    @Test fun nonSimAlertCannotSupplyIdentity() {
        assertNull(SimCallerPolicy.merge(alert("2025550147"), alert(name = "Other")).callerNumber)
    }

    @Test fun freshRingingIntervalDoesNotReuseOldDetails() {
        assertNull(SimCallerPolicy.merge(null, alert(name = "Other")).callerNumber)
    }

    @Test fun sameIdentityUsesStableKey() {
        val first = SimCallerPolicy.merge(null, alert(name = "Test").copy(key = "a"))
        val next = SimCallerPolicy.merge(first, alert(name = "Test").copy(key = "b"))
        assertEquals(first, next)
    }
}
