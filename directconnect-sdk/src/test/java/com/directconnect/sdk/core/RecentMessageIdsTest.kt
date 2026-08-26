package com.directconnect.sdk.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecentMessageIdsTest {

    @Test
    fun markSeen_isTrueOnlyTheFirstTime() {
        val seen = RecentMessageIds(maxSize = 4)
        assertTrue(seen.markSeen(42))
        assertFalse(seen.markSeen(42))
        assertFalse(seen.markSeen(42))
    }

    @Test
    fun markSeen_forgetsTheOldestIdOnceTheCacheIsFull() {
        val seen = RecentMessageIds(maxSize = 3)
        seen.markSeen(1)
        seen.markSeen(2)
        seen.markSeen(3)
        seen.markSeen(4)

        assertTrue("id 1 should have been evicted", seen.markSeen(1))
        assertFalse("id 3 should still be remembered", seen.markSeen(3))
    }

    @Test
    fun clear_forgetsEverything() {
        val seen = RecentMessageIds(maxSize = 4)
        seen.markSeen(7)
        seen.clear()
        assertTrue(seen.markSeen(7))
    }
}
