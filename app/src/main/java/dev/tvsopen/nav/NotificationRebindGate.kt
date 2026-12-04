package dev.tvsopen.nav

/** Adapted from Kasun-Vishvajith's NotificationRebindGate; shared across
 * listener callbacks and activity resumes. Access and actual binding differ.
 */
internal class NotificationRebindGate {
    private var lastRequestAt: Long? = null

    @Synchronized fun onConnected() { lastRequestAt = null }

    @Synchronized fun shouldRequest(accessGranted: Boolean, connected: Boolean, now: Long): Boolean {
        if (!accessGranted || connected) return false
        val last = lastRequestAt
        if (last != null && now - last < 10_000L) return false
        lastRequestAt = now
        return true
    }
}
