package com.directconnect.sdk.protocol

class ProtocolVersionMismatchException(
    val actualVersion: Int
) : MalformedPacketException(
    "Protocol version mismatch: expected ${ProtocolConstants.PROTOCOL_VERSION}, got $actualVersion"
)
