package com.directconnect.sdk.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MessageIdGeneratorTest {

    @Test
    fun next_startsAtOneAndIncrements() {
        val generator = MessageIdGenerator()
        assertEquals(1L, generator.next())
        assertEquals(2L, generator.next())
        assertEquals(3L, generator.next())
    }

    @Test
    fun next_generatesUniqueIds() {
        val generator = MessageIdGenerator()
        val ids = (1..1_000).map { generator.next() }.toSet()
        assertEquals(1_000, ids.size)
    }

    @Test
    fun next_isThreadSafe() {
        val generator = MessageIdGenerator()
        val ids = Collections.synchronizedSet(mutableSetOf<Long>())
        val threads = 8
        val perThread = 250
        val latch = CountDownLatch(threads)
        val executor = Executors.newFixedThreadPool(threads)

        repeat(threads) {
            executor.execute {
                repeat(perThread) { ids.add(generator.next()) }
                latch.countDown()
            }
        }

        latch.await(5, TimeUnit.SECONDS)
        executor.shutdownNow()
        assertEquals(threads * perThread, ids.size)
        assertNotEquals(0L, ids.minOrNull())
    }
}
