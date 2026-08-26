package com.directconnect.sdk.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PacketCodecTest {

    @Test
    fun encodeThenDecode_restoresAllFields() {
        val original = Packet(
            protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
            messageType = MessageType.MESSAGE,
            messageId = 42L,
            payload = "hello-direct-connect".toByteArray()
        )

        val encoded = PacketEncoder.encode(original)
        val decoded = PacketDecoder.decode(encoded)

        assertEquals(original, decoded)
        assertEquals(original.payloadLength, decoded.payloadLength)
    }

    @Test
    fun encodeThenDecode_emptyPayload() {
        val original = Packet(
            protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
            messageType = MessageType.PING,
            messageId = 1L,
            payload = ByteArray(0)
        )

        val decoded = PacketDecoder.decode(PacketEncoder.encode(original))
        assertEquals(original, decoded)
        assertEquals(0, decoded.payloadLength)
    }

    @Test
    fun encode_usesFixedHeaderSize() {
        val packet = Packet(
            protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
            messageType = MessageType.ACK,
            messageId = 99L,
            payload = byteArrayOf(1, 2, 3)
        )

        val encoded = PacketEncoder.encode(packet)
        assertEquals(ProtocolConstants.HEADER_SIZE + 3, encoded.size)
        assertEquals(0xDC.toByte(), encoded[0])
        assertEquals(0x01.toByte(), encoded[1])
        assertEquals(ProtocolConstants.PROTOCOL_VERSION.toByte(), encoded[2])
        assertEquals(MessageType.ACK.code.toByte(), encoded[3])
    }

    @Test
    fun decode_roundTripAllMessageTypes() {
        MessageType.entries.forEach { type ->
            val packet = Packet(
                protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
                messageType = type,
                messageId = type.code.toLong(),
                payload = byteArrayOf(type.code.toByte())
            )
            assertEquals(packet, PacketDecoder.decode(PacketEncoder.encode(packet)))
        }
    }

    @Test
    fun decode_rejectsEmptyArray() {
        assertMalformed(ByteArray(0))
    }

    @Test
    fun decode_rejectsShortHeader() {
        assertMalformed(ByteArray(ProtocolConstants.HEADER_SIZE - 1))
    }

    @Test
    fun decode_rejectsInvalidMagic() {
        val valid = PacketEncoder.encode(
            Packet(
                protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
                messageType = MessageType.HELLO,
                messageId = 1L,
                payload = ByteArray(0)
            )
        )
        valid[0] = 0x00
        valid[1] = 0x00
        assertMalformed(valid)
    }

    @Test
    fun decode_rejectsUnknownMessageType() {
        val valid = PacketEncoder.encode(
            Packet(
                protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
                messageType = MessageType.HELLO,
                messageId = 1L,
                payload = ByteArray(0)
            )
        )
        valid[3] = 0x7F
        assertMalformed(valid)
    }

    @Test
    fun decode_rejectsProtocolVersionMismatch() {
        val valid = PacketEncoder.encode(
            Packet(
                protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
                messageType = MessageType.HELLO,
                messageId = 1L,
                payload = ByteArray(0)
            )
        )
        valid[2] = 99
        assertMalformed(valid)
    }

    @Test
    fun decode_rejectsPayloadLengthMismatch() {
        val valid = PacketEncoder.encode(
            Packet(
                protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
                messageType = MessageType.MESSAGE,
                messageId = 1L,
                payload = byteArrayOf(1, 2, 3, 4)
            )
        )
        val truncated = valid.copyOf(valid.size - 1)
        assertMalformed(truncated)
    }

    @Test
    fun decode_rejectsExtraTrailingBytes() {
        val valid = PacketEncoder.encode(
            Packet(
                protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
                messageType = MessageType.MESSAGE,
                messageId = 1L,
                payload = byteArrayOf(1, 2)
            )
        )
        assertMalformed(valid + byteArrayOf(99))
    }

    @Test
    fun decode_rejectsNegativePayloadLength() {
        val bytes = PacketEncoder.encode(
            Packet(
                protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
                messageType = MessageType.MESSAGE,
                messageId = 1L,
                payload = ByteArray(0)
            )
        )
        // payloadLength sits in the last 4 bytes of the 16-byte header
        bytes[12] = 0xFF.toByte()
        bytes[13] = 0xFF.toByte()
        bytes[14] = 0xFF.toByte()
        bytes[15] = 0xFF.toByte()
        assertMalformed(bytes)
    }

    @Test
    fun encodeDecode_binaryPayloadIsUnchanged() {
        val payload = byteArrayOf(0x00, 0xFF.toByte(), 0x7F, 0x80.toByte())
        val decoded = PacketDecoder.decode(
            PacketEncoder.encode(
                Packet(
                    protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
                    messageType = MessageType.FILE_CHUNK,
                    messageId = Long.MAX_VALUE,
                    payload = payload
                )
            )
        )
        assertArrayEquals(payload, decoded.payload)
    }

    private fun assertMalformed(bytes: ByteArray) {
        try {
            PacketDecoder.decode(bytes)
            throw AssertionError("Expected MalformedPacketException")
        } catch (error: MalformedPacketException) {
            assertTrue(error.message!!.isNotBlank())
        }
    }
}
