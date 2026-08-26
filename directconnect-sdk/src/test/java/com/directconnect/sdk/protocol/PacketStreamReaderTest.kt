package com.directconnect.sdk.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

class PacketStreamReaderTest {

    @Test
    fun readPacket_fullPacketInOneRead() {
        val original = sample(MessageType.MESSAGE, 10L, "hello".toByteArray())
        val reader = PacketStreamReader(ByteArrayInputStream(PacketEncoder.encode(original)))
        assertEquals(original, reader.readPacket())
        assertNull(reader.readPacket())
    }

    @Test
    fun readPacket_partialReadsStillAssembleOnePacket() {
        val original = sample(MessageType.FILE_CHUNK, 3L, ByteArray(40) { it.toByte() })
        val encoded = PacketEncoder.encode(original)
        val reader = PacketStreamReader(ChunkedInputStream(encoded, chunkSize = 3))
        assertEquals(original, reader.readPacket())
    }

    @Test
    fun readPacket_multiplePacketsInOneStream() {
        val first = sample(MessageType.HELLO, 1L, HandshakeCodec.encodeHello())
        val second = sample(MessageType.MESSAGE, 2L, "second".toByteArray())
        val stream = PacketEncoder.encode(first) + PacketEncoder.encode(second)
        val reader = PacketStreamReader(ByteArrayInputStream(stream))
        assertEquals(first, reader.readPacket())
        assertEquals(second, reader.readPacket())
        assertNull(reader.readPacket())
    }

    @Test
    fun readPacket_rejectsPayloadLargerThanMaximum() {
        val header = PacketEncoder.encode(sample(MessageType.MESSAGE, 1L, ByteArray(0)))
        val tooLarge = header.copyOf()
        val invalidLength = ProtocolConstants.MAX_PAYLOAD_SIZE + 1
        tooLarge[12] = ((invalidLength ushr 24) and 0xFF).toByte()
        tooLarge[13] = ((invalidLength ushr 16) and 0xFF).toByte()
        tooLarge[14] = ((invalidLength ushr 8) and 0xFF).toByte()
        tooLarge[15] = (invalidLength and 0xFF).toByte()

        try {
            PacketStreamReader(ByteArrayInputStream(tooLarge)).readPacket()
            throw AssertionError("Expected MalformedPacketException")
        } catch (error: MalformedPacketException) {
            assertTrue(error.message!!.contains("exceeds maximum"))
        }
    }

    @Test
    fun readPacket_rejectsNegativePayloadLength() {
        val header = PacketEncoder.encode(sample(MessageType.MESSAGE, 1L, ByteArray(0)))
        header[12] = 0xFF.toByte()
        header[13] = 0xFF.toByte()
        header[14] = 0xFF.toByte()
        header[15] = 0xFF.toByte()
        try {
            PacketStreamReader(ByteArrayInputStream(header)).readPacket()
            throw AssertionError("Expected MalformedPacketException")
        } catch (error: MalformedPacketException) {
            assertTrue(error.message!!.contains("Negative"))
        }
    }

    @Test
    fun readPacket_protocolVersionMismatch() {
        val packet = Packet(
            protocolVersion = 99,
            messageType = MessageType.HELLO,
            messageId = 1L,
            payload = HandshakeCodec.encodeHello(99)
        )
        try {
            PacketStreamReader(ByteArrayInputStream(PacketEncoder.encode(packet))).readPacket()
            throw AssertionError("Expected ProtocolVersionMismatchException")
        } catch (error: ProtocolVersionMismatchException) {
            assertEquals(99, error.actualVersion)
        }
    }

    @Test
    fun readPacket_emptyStreamReturnsNull() {
        val reader = PacketStreamReader(ByteArrayInputStream(ByteArray(0)))
        assertNull(reader.readPacket())
    }

    private fun sample(type: MessageType, id: Long, payload: ByteArray): Packet = Packet(
        protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
        messageType = type,
        messageId = id,
        payload = payload
    )

    private class ChunkedInputStream(
        private val data: ByteArray,
        private val chunkSize: Int
    ) : InputStream() {
        private var offset = 0

        override fun read(): Int {
            if (offset >= data.size) return -1
            val value = data[offset].toInt() and 0xFF
            offset += 1
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (offset >= data.size) return -1
            val n = minOf(chunkSize, len, data.size - offset)
            System.arraycopy(data, offset, b, off, n)
            offset += n
            return n
        }
    }
}
