package com.directconnect.sdk.protocol

object ProtocolConstants {
    /** Two-byte magic so random data is rejected quickly. "DC" + version nibble style: 0xDC01. */
    const val MAGIC = 0xDC01
    const val PROTOCOL_VERSION = 1
    const val HEADER_SIZE = 16
    const val MAX_PAYLOAD_SIZE = 1_048_576
}
