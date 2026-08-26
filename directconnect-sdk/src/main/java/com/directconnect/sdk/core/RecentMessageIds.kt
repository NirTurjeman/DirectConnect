package com.directconnect.sdk.core

/**
 * Remembers the last [maxSize] message IDs delivered to the application so a
 * retransmission (sent when an ACK was lost) is ACKed again but not delivered twice.
 */
internal class RecentMessageIds(private val maxSize: Int = DEFAULT_MAX_SIZE) {
    private val ids = LinkedHashSet<Long>()

    /**
     * @return true the first time this ID is seen, false for a duplicate.
     */
    fun markSeen(messageId: Long): Boolean {
        if (!ids.add(messageId)) return false
        if (ids.size > maxSize) {
            ids.remove(ids.first())
        }
        return true
    }

    fun clear() {
        ids.clear()
    }

    companion object {
        const val DEFAULT_MAX_SIZE = 256
    }
}
