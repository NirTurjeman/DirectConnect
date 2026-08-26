package com.directconnect.sdk.core

import com.directconnect.sdk.protocol.Packet

sealed class AckResult {
    data class Retry(val packet: Packet, val attempt: Int) : AckResult()
    data class Failed(val packet: Packet) : AckResult()
}

/**
 * Tracks outgoing packets that require an ACK.
 *
 * Call [processTimeouts] with a timestamp (real or fake) to retry or fail deliveries.
 * DirectConnectClient runs this on a loop while a session is CONNECTED.
 */
class AckManager(
    val ackTimeoutMs: Long = DEFAULT_TIMEOUT_MS,
    val maxRetries: Int = DEFAULT_MAX_RETRIES
) {
    private val lock = Any()
    private val pending = mutableMapOf<Long, PendingAck>()

    private data class PendingAck(
        val packet: Packet,
        val lastSentAtMs: Long,
        val retryCount: Int
    )

    fun trackOutgoing(packet: Packet, nowMs: Long = System.currentTimeMillis()) {
        if (!packet.messageType.requiresAck) return
        synchronized(lock) {
            pending[packet.messageId] = PendingAck(packet, nowMs, retryCount = 0)
        }
    }

    /**
     * @return true if a pending packet with this ID was waiting for ACK.
     */
    fun handleAck(messageId: Long): Boolean {
        synchronized(lock) {
            val removed = pending.remove(messageId)
            return removed != null
        }
    }

    fun processTimeouts(nowMs: Long = System.currentTimeMillis()): List<AckResult> {
        val results = mutableListOf<AckResult>()
        synchronized(lock) {
            val expiredIds = pending.values
                .filter { nowMs - it.lastSentAtMs >= ackTimeoutMs }
                .map { it.packet.messageId }

            for (id in expiredIds) {
                val item = pending[id] ?: continue
                if (item.retryCount < maxRetries) {
                    val retried = item.copy(
                        lastSentAtMs = nowMs,
                        retryCount = item.retryCount + 1
                    )
                    pending[id] = retried
                    results += AckResult.Retry(retried.packet, retried.retryCount)
                } else {
                    pending.remove(id)
                    results += AckResult.Failed(item.packet)
                }
            }
        }
        return results
    }

    fun pendingCount(): Int = synchronized(lock) { pending.size }

    fun clear() {
        synchronized(lock) { pending.clear() }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 2_000L
        const val DEFAULT_MAX_RETRIES = 3
    }
}
