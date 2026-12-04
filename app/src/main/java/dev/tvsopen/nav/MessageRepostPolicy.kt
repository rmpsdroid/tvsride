package dev.tvsopen.nav

/** Short, bounded, in-memory notification repost suppression. Never log message identity. */
internal class MessageRepostPolicy {
    private data class Entry(
        val sender: String, val body: String, val count: Int, val messageTimeMs: Long?,
        val withText: Boolean, val seenAt: Long,
    )
    private val recent = LinkedHashMap<String, Entry>()

    @Synchronized
    fun isRepost(key: String, sender: String, body: String, count: Int, messageTimeMs: Long?,
                 withText: Boolean, now: Long): Boolean {
        recent.entries.removeAll { now - it.value.seenAt !in 0..5_000L }
        val current = Entry(sender, body, count, messageTimeMs, withText, now)
        val old = recent[key]
        val window = if (messageTimeMs != null) 5_000L else 1_000L
        if (old != null && body.isNotBlank() && old.copy(seenAt = now) == current &&
            now - old.seenAt in 0..window) return true
        recent.remove(key)
        recent[key] = current
        while (recent.size > 32) recent.remove(recent.keys.first())
        return false
    }

    @Synchronized
    fun forget(key: String) { recent.remove(key) }
}
