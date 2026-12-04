package dev.tvsopen.transport

/** Adapted from Kasun-Vishvajith/TVSRideCompanion, codex/tvs-diagnostic-bench.
 * Preserve existing no-response behavior when advertised; require a response
 * on write-only characteristics. See docs/FORK_INTEGRATION.md for attribution.
 */
internal enum class GattWriteMode { RESPONSE, NO_RESPONSE }

internal object GattWritePolicy {
    fun mode(properties: Int): GattWriteMode? = when {
        (properties and 0x04) != 0 -> GattWriteMode.NO_RESPONSE
        (properties and 0x08) != 0 -> GattWriteMode.RESPONSE
        else -> null
    }
}
