package com.directconnect.sdk.protocol

import com.directconnect.sdk.core.AckManager
import com.directconnect.sdk.model.Capability
import com.directconnect.sdk.model.Peer
import com.directconnect.sdk.model.PeerPlatform
import com.directconnect.sdk.model.TransportType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class HandshakeAndAckProtocolTest {

    private val peer = Peer(
        id = "abc",
        displayName = "Pixel 9",
        platform = PeerPlatform.ANDROID,
        availableTransports = setOf(TransportType.BLUETOOTH),
        capabilities = setOf(Capability.MESSAGE, Capability.ACK_RETRY)
    )

    @Test
    fun connectionRequestPayload_roundTrip() {
        val encoded = HandshakeCodec.encodePeerInfo(peer)
        val decoded = HandshakeCodec.decodePeerInfo(encoded)
        assertEquals(ProtocolConstants.PROTOCOL_VERSION, decoded.protocolVersion)
        assertEquals("abc", decoded.peerId)
        assertEquals("Pixel 9", decoded.displayName)
        assertEquals(PeerPlatform.ANDROID, decoded.platform)
    }

    @Test
    fun connectionRequestPayload_detectsProtocolVersionMismatch() {
        val encoded = HandshakeCodec.encodePeerInfo(peer, protocolVersion = 99)
        val decoded = HandshakeCodec.decodePeerInfo(encoded)
        assertEquals(99, decoded.protocolVersion)
        assertTrue(decoded.protocolVersion != ProtocolConstants.PROTOCOL_VERSION)
    }

    /** MESSAGE and FILE_CHUNK are the only packets the SDK retries until acknowledged. */
    @Test
    fun onlyMessageAndFileChunkRequireAck() {
        val reliable = setOf(MessageType.MESSAGE, MessageType.FILE_CHUNK)
        reliable.forEach { assertTrue("$it must require an ACK", it.requiresAck) }
        MessageType.entries
            .filterNot { it in reliable }
            .forEach { assertFalse("$it must not require an ACK", it.requiresAck) }
    }

    @Test
    fun simulatedMessage_thenAck_usesSameMessageId() {
        val manager = AckManager()
        val message = Packet(
            protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
            messageType = MessageType.MESSAGE,
            messageId = 55L,
            payload = "hello".toByteArray()
        )
        manager.trackOutgoing(message)

        val incoming = PacketStreamReader(ByteArrayInputStream(PacketEncoder.encode(message))).readPacket()
        assertEquals(MessageType.MESSAGE, incoming!!.messageType)

        val ack = Packet(
            protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
            messageType = MessageType.ACK,
            messageId = incoming.messageId,
            payload = ByteArray(0)
        )
        assertFalse(ack.messageType.requiresAck)
        manager.trackOutgoing(ack)
        assertEquals(1, manager.pendingCount())

        val readAck = PacketStreamReader(ByteArrayInputStream(PacketEncoder.encode(ack))).readPacket()
        assertEquals(55L, readAck!!.messageId)
        assertTrue(manager.handleAck(readAck.messageId))
        assertEquals(0, manager.pendingCount())
    }

    @Test
    fun capabilities_roundTrip() {
        val encoded = HandshakeCodec.encodeCapabilities(peer.capabilities)
        assertEquals(peer.capabilities, HandshakeCodec.decodeCapabilities(encoded))
    }
}
