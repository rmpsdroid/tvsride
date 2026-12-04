package dev.tvsopen.transport

import dev.tvsopen.protocol.VehicleModel

/**
 * Pure connection policy shared by the ride service and JVM tests.
 *
 * Companion-device presence can fire while a manual or scheduled connection
 * attempt is already in progress. A second GATT client for the same vehicle
 * is unnecessary and can race the first client during service discovery.
 */
internal object RideConnectionPolicy {

    // Fast recovery after ignition cycle; stop frequent retries after ten failures.
    fun reconnectDelayMs(attempt: Int): Long = when (attempt) {
        0 -> 5_000L
        1 -> 10_000L
        2 -> 20_000L
        3 -> 40_000L
        in 4..9 -> 60_000L
        else -> 180_000L
    }

    // At most one retry of a failed service-discovery request on the same GATT.
    fun canRetryDiscovery(attempts: Int): Boolean = attempts == 1

    fun effectiveState(actual: ConnectionState, waitingToStart: Boolean): ConnectionState =
        if (actual == ConnectionState.DISCONNECTED && waitingToStart) ConnectionState.CONNECTING else actual

    fun isDuplicateActiveConnection(
        currentAddress: String?,
        currentModel: VehicleModel,
        currentState: ConnectionState?,
        requestedAddress: String,
        requestedModel: VehicleModel,
    ): Boolean {
        val linkIsActive = currentState == ConnectionState.SCANNING ||
            currentState == ConnectionState.CONNECTING ||
            currentState == ConnectionState.CONNECTED

        return linkIsActive &&
            currentAddress?.equals(requestedAddress, ignoreCase = true) == true &&
            currentModel == requestedModel
    }
}
