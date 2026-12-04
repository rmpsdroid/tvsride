package dev.tvsopen.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionCallLifecycleTest {
    private fun resetSession() {
        Session.clearActiveCall()
        Session.onAlert(null)
    }

    @Test
    fun notificationRemovalDoesNotClearAnActiveSimCall() {
        resetSession()
        Session.setSimCallRinging(true)
        Session.onSimIncomingAlert(
            ClusterAlert(
                kind = ClusterAlert.Kind.CALL,
                title = "Incoming call",
                key = "samsung-call-notification",
            ),
        )

        Session.clearAlert("samsung-call-notification")

        assertEquals(ClusterAlert.Kind.CALL, Session.alert.value?.kind)
        Session.setSimCallRinging(false)
        assertNull(Session.alert.value)
    }

    @Test
    fun messageDoesNotReplaceAnActiveCallAndIsRestoredAfterCallEnds() {
        resetSession()
        Session.setSimCallRinging(true)
        Session.onSimIncomingAlert(
            ClusterAlert(
                kind = ClusterAlert.Kind.CALL,
                title = "Alice",
                key = "samsung-call-notification",
                callerName = "Alice",
            ),
        )
        Session.onAlert(
            ClusterAlert(
                kind = ClusterAlert.Kind.MESSAGE,
                title = "Hello",
                key = "whatsapp-message",
                messageSender = "Bob",
                messageBody = "Hello",
            ),
        )

        assertEquals(ClusterAlert.Kind.CALL, Session.alert.value?.kind)

        Session.setSimCallRinging(false)

        assertEquals(ClusterAlert.Kind.MESSAGE, Session.alert.value?.kind)
        assertEquals("Bob", Session.alert.value?.messageSender)
    }

    @Test
    fun messageRemovedDuringCallIsNotRestoredAfterCallEnds() {
        resetSession()
        Session.setSimCallRinging(true)
        Session.onSimIncomingAlert(
            ClusterAlert(
                kind = ClusterAlert.Kind.CALL,
                title = "Alice",
                key = "samsung-call-notification",
            ),
        )
        Session.onAlert(
            ClusterAlert(
                kind = ClusterAlert.Kind.MESSAGE,
                title = "Hello",
                key = "whatsapp-message",
            ),
        )

        Session.clearAlert("whatsapp-message")
        Session.setSimCallRinging(false)

        assertNull(Session.alert.value)
    }

    @Test
    fun notificationOnlyCallClearsWhenItsNotificationIsRemoved() {
        resetSession()
        Session.onAlert(
            ClusterAlert(
                kind = ClusterAlert.Kind.CALL,
                title = "Alice",
                key = "voip-call-notification",
                callerName = "Alice",
            ),
        )

        Session.clearAlert("voip-call-notification")

        assertNull(Session.alert.value)
    }

    @Test
    fun answeredCallSuppressesLateNotificationAndFallback() {
        resetSession()
        val alert = ClusterAlert(ClusterAlert.Kind.CALL, "Test", callerName = "Test")
        Session.setSimCallRinging(true)
        assertTrue(Session.onSimIncomingAlert(alert))
        Session.setSimCallRinging(false)
        assertNull(Session.alert.value)
        assertFalse(Session.onSimIncomingAlert(alert))
        assertFalse(Session.onSimIncomingAlert(alert, fallbackOnly = true))
        assertNull(Session.alert.value)
    }

    @Test
    fun secondRingingIntervalDoesNotInheritOldNumber() {
        resetSession()
        Session.setSimCallRinging(true)
        Session.onSimIncomingAlert(ClusterAlert(ClusterAlert.Kind.CALL, "First",
            callerNumber = "2025550147", callerCountryCode = "1"))
        Session.setSimCallRinging(false)
        Session.setSimCallRinging(true)
        Session.onSimIncomingAlert(ClusterAlert(ClusterAlert.Kind.CALL, "Second", callerName = "Second"))
        assertNull(Session.alert.value?.callerNumber)
        assertNull(Session.alert.value?.callerCountryCode)
        Session.setSimCallRinging(false)
    }

    @Test
    fun simStateDoesNotClearAnUnrelatedNotificationOnlyCall() {
        resetSession()
        val alert = ClusterAlert(ClusterAlert.Kind.CALL, "Test", key = "voip")
        Session.onAlert(alert)
        Session.setSimCallRinging(false)
        assertEquals(alert, Session.alert.value)
        Session.clearAlert("voip")
    }

    @Test
    fun fallbackDoesNotReplaceRichCallerDetails() {
        resetSession()
        Session.setSimCallRinging(true)
        Session.onSimIncomingAlert(ClusterAlert(ClusterAlert.Kind.CALL, "Test", callerName = "Test"))
        assertFalse(Session.onSimIncomingAlert(
            ClusterAlert(ClusterAlert.Kind.CALL, "Incoming call"), fallbackOnly = true))
        assertEquals("Test", Session.alert.value?.callerName)
        Session.setSimCallRinging(false)
    }

    @Test
    fun callSummaryDoesNotOverrideOrQueueDuringRinging() {
        resetSession()
        Session.setSimCallRinging(true)
        Session.onSimIncomingAlert(ClusterAlert(ClusterAlert.Kind.CALL, "Test"))
        Session.onAlert(ClusterAlert(ClusterAlert.Kind.MESSAGE, "MISSED CALL", callSummary = true))
        assertEquals(ClusterAlert.Kind.CALL, Session.alert.value?.kind)
        Session.setSimCallRinging(false)
        assertNull(Session.alert.value)
    }

    @Test
    fun callSummaryIsNotRestoredAfterRealIncomingCall() {
        resetSession()
        Session.onAlert(ClusterAlert(ClusterAlert.Kind.MESSAGE, "MISSED CALL", callSummary = true))
        Session.setSimCallRinging(true)
        Session.onSimIncomingAlert(ClusterAlert(ClusterAlert.Kind.CALL, "Test"))
        Session.setSimCallRinging(false)
        assertNull(Session.alert.value)
    }

    @Test
    fun completedMessageReleasesOnlyExactAlert() {
        resetSession()
        val first = ClusterAlert(ClusterAlert.Kind.MESSAGE, "Test", key = "same", messagePostedAtMs = 1L)
        val later = first.copy(messagePostedAtMs = 2L)
        Session.onAlert(first)
        Session.onAlert(later)
        Session.completeMessage(first)
        assertEquals(later, Session.alert.value)
        Session.completeMessage(later)
        assertNull(Session.alert.value)
    }

    @Test
    fun completedMessageCannotClearIncomingCallOrRestoreSentMessage() {
        resetSession()
        val msg = ClusterAlert(ClusterAlert.Kind.MESSAGE, "Test", key = "msg")
        Session.onAlert(msg)
        Session.setSimCallRinging(true)
        Session.onSimIncomingAlert(ClusterAlert(ClusterAlert.Kind.CALL, "Test caller"))
        Session.completeMessage(msg)
        assertEquals(ClusterAlert.Kind.CALL, Session.alert.value?.kind)
        Session.setSimCallRinging(false)
        assertNull(Session.alert.value)
    }
}
