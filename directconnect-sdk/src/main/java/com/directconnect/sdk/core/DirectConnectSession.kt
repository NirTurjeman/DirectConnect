package com.directconnect.sdk.core

import com.directconnect.sdk.model.Peer
import com.directconnect.sdk.model.TransportType

/**
 * An approved logical connection between two peers.
 */
data class DirectConnectSession(
    val sessionId: String,
    val localPeer: Peer,
    val remotePeer: Peer,
    val transportType: TransportType,
    val connectionTime: Long
)
