package com.directconnect.sdk.core

import com.directconnect.sdk.protocol.MessageType
import com.directconnect.sdk.protocol.Packet
import com.directconnect.sdk.protocol.ProtocolConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AckManagerTest {

    private val manager = AckManager(ackTimeoutMs = 2_000, maxRetries = 3)

    @Test
    fun handleAck_matchesTrackedPacketByMessageId() {
        val packet = packet(messageId = 42, type = MessageType.MESSAGE)
        manager.trackOutgoing(packet, nowMs = 0)

        assertEquals(1, manager.pendingCount())
        assertTrue(manager.handleAck(42))
        assertEquals(0, manager.pendingCount())
        assertFalse(manager.handleAck(42))
    }

    @Test
    fun handleAck_ignoresUnknownMessageId() {
        assertFalse(manager.handleAck(999))
    }

    @Test
    fun trackOutgoing_ignoresPacketsThatDoNotRequireAck() {
        manager.trackOutgoing(packet(messageId = 1, type = MessageType.ACK), nowMs = 0)
        manager.trackOutgoing(packet(messageId = 2, type = MessageType.HELLO), nowMs = 0)
        manager.trackOutgoing(packet(messageId = 3, type = MessageType.CONNECTION_REQUEST), nowMs = 0)
        manager.trackOutgoing(packet(messageId = 4, type = MessageType.DEVICE_INFO), nowMs = 0)
        assertEquals(0, manager.pendingCount())
    }

    @Test
    fun processTimeouts_doesNothingBeforeTimeout() {
        manager.trackOutgoing(packet(messageId = 1, type = MessageType.MESSAGE), nowMs = 0)
        val results = manager.processTimeouts(nowMs = 1_999)
        assertTrue(results.isEmpty())
        assertEquals(1, manager.pendingCount())
    }

    @Test
    fun processTimeouts_retriesUntilMaxRetries() {
        val packet = packet(messageId = 7, type = MessageType.MESSAGE)
        manager.trackOutgoing(packet, nowMs = 0)

        val first = manager.processTimeouts(nowMs = 2_000).single() as AckResult.Retry
        assertEquals(1, first.attempt)
        assertEquals(packet, first.packet)
        assertEquals(packet.messageId, first.packet.messageId)

        val second = manager.processTimeouts(nowMs = 4_000).single() as AckResult.Retry
        assertEquals(2, second.attempt)

        val third = manager.processTimeouts(nowMs = 6_000).single() as AckResult.Retry
        assertEquals(3, third.attempt)
        assertEquals(1, manager.pendingCount())
    }

    @Test
    fun processTimeouts_failsAfterMaximumRetries() {
        val packet = packet(messageId = 8, type = MessageType.MESSAGE)
        manager.trackOutgoing(packet, nowMs = 0)

        manager.processTimeouts(nowMs = 2_000)
        manager.processTimeouts(nowMs = 4_000)
        manager.processTimeouts(nowMs = 6_000)

        val failed = manager.processTimeouts(nowMs = 8_000).single() as AckResult.Failed
        assertEquals(packet, failed.packet)
        assertEquals(0, manager.pendingCount())
    }

    @Test
    fun processTimeouts_doesNotFailIfAckArrivesInTime() {
        val packet = packet(messageId = 11, type = MessageType.MESSAGE)
        manager.trackOutgoing(packet, nowMs = 0)
        manager.processTimeouts(nowMs = 2_000)
        assertTrue(manager.handleAck(11))
        assertTrue(manager.processTimeouts(nowMs = 4_000).isEmpty())
    }

    @Test
    fun timeoutAndRetries_areConfigurable() {
        val custom = AckManager(ackTimeoutMs = 100, maxRetries = 1)
        custom.trackOutgoing(packet(messageId = 1, type = MessageType.MESSAGE), nowMs = 0)

        val retry = custom.processTimeouts(nowMs = 100).single() as AckResult.Retry
        assertEquals(1, retry.attempt)

        val failed = custom.processTimeouts(nowMs = 200).single() as AckResult.Failed
        assertEquals(1L, failed.packet.messageId)
    }

    private fun packet(messageId: Long, type: MessageType): Packet = Packet(
        protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
        messageType = type,
        messageId = messageId,
        payload = byteArrayOf(1)
    )
}
