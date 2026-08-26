package com.directconnect.sdk.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The only place that validates and decodes DirectConnect packet bytes.
 * [PacketStreamReader] handles framing and then calls [decode].
 */
object PacketDecoder {

    /**
     * Reads the declared payload length from a complete 16-byte header and range-checks it.
     * A stream reader needs this before it can read the rest of the packet.
     */
    fun payloadLengthOf(header: ByteArray): Int {
        if (header.size < ProtocolConstants.HEADER_SIZE) {
            throw MalformedPacketException(
                "Header too short: expected ${ProtocolConstants.HEADER_SIZE} bytes, got ${header.size}"
            )
        }
        val payloadLength = ByteBuffer.wrap(header, 12, 4).order(ByteOrder.BIG_ENDIAN).int
        if (payloadLength < 0) {
            throw MalformedPacketException("Negative payload length: $payloadLength")
        }
        if (payloadLength > ProtocolConstants.MAX_PAYLOAD_SIZE) {
            throw MalformedPacketException(
                "Payload length $payloadLength exceeds maximum ${ProtocolConstants.MAX_PAYLOAD_SIZE}"
            )
        }
        return payloadLength
    }

    fun decode(bytes: ByteArray): Packet {
        val payloadLength = payloadLengthOf(bytes)
        val expectedSize = ProtocolConstants.HEADER_SIZE + payloadLength
        if (bytes.size != expectedSize) {
            throw MalformedPacketException(
                "Payload length mismatch: header says $payloadLength bytes, packet carries ${bytes.size - ProtocolConstants.HEADER_SIZE}"
            )
        }

        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val magic = buffer.short.toInt() and 0xFFFF
        if (magic != ProtocolConstants.MAGIC) {
            throw MalformedPacketException(
                "Invalid magic: expected 0x${ProtocolConstants.MAGIC.toString(16)}, got 0x${magic.toString(16)}"
            )
        }

        val protocolVersion = buffer.get().toInt() and 0xFF
        if (protocolVersion != ProtocolConstants.PROTOCOL_VERSION) {
            throw ProtocolVersionMismatchException(protocolVersion)
        }

        val typeCode = buffer.get().toInt() and 0xFF
        val messageType = MessageType.fromCode(typeCode)
            ?: throw MalformedPacketException("Unknown message type: $typeCode")

        val messageId = buffer.long
        buffer.int // payloadLength, already validated above

        val payload = ByteArray(payloadLength)
        buffer.get(payload)

        return Packet(
            protocolVersion = protocolVersion,
            messageType = messageType,
            messageId = messageId,
            payload = payload
        )
    }
}
