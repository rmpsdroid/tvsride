package dev.tvsopen.nav

/**
 * Decides whether a quiet period really means navigation ended.
 *
 * A maps app that is backgrounded — the rider opening the camera is enough —
 * can stop reposting its notification for minutes while the route is still
 * live and the cluster should keep showing the last turn. Silence alone must
 * therefore never clear the HUD; the ongoing notification is the authority.
 */
internal object NavWatchdogPolicy {
    fun shouldClear(
        hudActive: Boolean,
        quietMs: Long,
        staleAfterMs: Long,
        navStillLive: Boolean,
    ): Boolean = hudActive && quietMs >= staleAfterMs && !navStillLive
}
