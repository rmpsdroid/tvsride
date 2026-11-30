package dev.tvsopen.session

/**
 * Merge only within the current ringing interval. A conflicting known identity
 * is treated as a replacement (e.g. call waiting), not a continuation.
 */
internal object SimCallerPolicy {
    fun merge(previous: ClusterAlert?, incoming: ClusterAlert): ClusterAlert {
        val next = incoming.copy(simIncoming = true, key = "telephony-sim-call")
        if (previous == null || !previous.simIncoming) return next
        val oldNumber = previous.callerNumber?.takeIf { it.isNotBlank() }
        val newNumber = next.callerNumber?.takeIf { it.isNotBlank() }
        val oldName = previous.callerName?.takeIf { it.isNotBlank() }
        val newName = next.callerName?.takeIf { it.isNotBlank() }
        if (oldNumber != null && newNumber != null && oldNumber != newNumber) return next
        if ((oldNumber == null || newNumber == null) && oldName != null && newName != null &&
            !oldName.equals(newName, ignoreCase = true)
        ) return next
        val number = newNumber ?: oldNumber
        val name = newName ?: oldName
        return next.copy(
            callerNumber = number,
            callerCountryCode = next.callerCountryCode?.takeIf { it.isNotBlank() } ?: previous.callerCountryCode,
            callerName = name,
            title = name ?: number ?: next.title,
            subtitle = next.subtitle.ifBlank { previous.subtitle },
        )
    }
}
