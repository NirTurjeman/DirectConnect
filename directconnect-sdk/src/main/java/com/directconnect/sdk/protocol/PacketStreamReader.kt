package com.directconnect.sdk.protocol

import java.io.InputStream

/**
 * Splits a byte stream into whole packets. RFCOMM may deliver one packet
 * across several [InputStream.read] calls, so the header and the payload
 * are each read to completion before [PacketDecoder] validates them.
 */
class PacketStreamReader(private val input: InputStream) {

    /**
     * @return the next packet, or null if the stream closed at a packet boundary.
     */
    fun readPacket(): Packet? {
        val header = readFully(ProtocolConstants.HEADER_SIZE) ?: return null
        val payloadLength = PacketDecoder.payloadLengthOf(header)
        if (payloadLength == 0) {
            return PacketDecoder.decode(header)
        }
        val payload = readFully(payloadLength)
            ?: throw MalformedPacketException("Stream ended before payload was complete")
        return PacketDecoder.decode(header + payload)
    }

    private fun readFully(count: Int): ByteArray? {
        val bytes = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(bytes, offset, count - offset)
            if (read == -1) {
                if (offset == 0) return null
                throw MalformedPacketException("Stream ended after $offset of $count bytes")
            }
            offset += read
        }
        return bytes
    }
}
