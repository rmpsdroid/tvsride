package dev.tvsopen.nav
import org.junit.Assert.*
import org.junit.Test

class MessageRepostPolicyTest {
    @Test fun identicalQuickRepostsSuppressedButNotLaterMessages() {
        val p = MessageRepostPolicy()
        assertFalse(p.isRepost("k", "A", "hello", 1, null, true, 1000))
        assertTrue(p.isRepost("k", "A", "hello", 1, null, true, 1680))
        assertFalse(p.isRepost("k", "A", "hello", 1, null, true, 2100))
    }
    @Test fun changedBodyCountTimestampOrKeyAreNotSuppressed() {
        val p = MessageRepostPolicy()
        assertFalse(p.isRepost("k", "A", "hello", 1, 10, true, 1000))
        assertFalse(p.isRepost("k", "A", "hello", 1, 11, true, 1100))
        assertTrue(p.isRepost("k", "A", "hello", 1, 11, true, 1200))
        assertFalse(p.isRepost("k", "A", "world", 1, 11, true, 1300))
        assertFalse(p.isRepost("k", "A", "world", 2, 11, true, 1400))
        assertFalse(p.isRepost("other", "A", "world", 2, 11, true, 1500))
        p.forget("other")
        assertFalse(p.isRepost("other", "A", "world", 2, 11, true, 1600))
    }
}
