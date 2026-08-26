package com.directconnect.sdk.core

import java.util.concurrent.atomic.AtomicLong

/**
 * Thread-safe generator for protocol message IDs.
 * IDs start at 1 and increase by 1 for each outgoing packet.
 */
class MessageIdGenerator(
    startValue: Long = 1L
) {
    private val nextId = AtomicLong(startValue)

    fun next(): Long = nextId.getAndIncrement()
}
