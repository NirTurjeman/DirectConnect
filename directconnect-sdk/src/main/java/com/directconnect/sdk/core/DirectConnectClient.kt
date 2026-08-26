package com.directconnect.sdk.core

import android.content.Context
import android.net.Uri
import android.os.Environment
import com.directconnect.sdk.error.DirectConnectError
import com.directconnect.sdk.model.DirectConnectEvent
import com.directconnect.sdk.model.Peer
import com.directconnect.sdk.model.TransportType
import com.directconnect.sdk.protocol.HandshakeCodec
import com.directconnect.sdk.protocol.MalformedPacketException
import com.directconnect.sdk.protocol.MessageType
import com.directconnect.sdk.protocol.Packet
import com.directconnect.sdk.protocol.PacketEncoder
import com.directconnect.sdk.protocol.ProtocolConstants
import com.directconnect.sdk.security.DecryptionFailedException
import com.directconnect.sdk.security.KeyDerivation
import com.directconnect.sdk.security.KeyExchange
import com.directconnect.sdk.security.ReplayDetectedException
import com.directconnect.sdk.security.SecureChannel
import com.directconnect.sdk.security.SessionKeys
import com.directconnect.sdk.transport.BluetoothSupport
import com.directconnect.sdk.transport.BluetoothTransport
import com.directconnect.sdk.transport.LinkEvent
import com.directconnect.sdk.transport.Transport
import com.directconnect.sdk.transfer.ChunkDeliveryFailedException
import com.directconnect.sdk.transfer.FileFailureReason
import com.directconnect.sdk.transfer.FileMetadata
import com.directconnect.sdk.transfer.FileSource
import com.directconnect.sdk.transfer.FileTransferCodec
import com.directconnect.sdk.transfer.IncomingFileTransfer
import com.directconnect.sdk.transfer.OutgoingFileTransfer
import com.directconnect.sdk.transfer.UriFileSource
import com.directconnect.sdk.transport.selectTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * Public entry point for DirectConnect.
 *
 * Messaging runs over Bluetooth Classic RFCOMM. Wi-Fi Direct, file transfer
 * and encryption are later phases.
 */
class DirectConnectClient(
    context: Context,
    val localPeer: Peer = Peer.createLocalAndroidPeer(context),
    ackTimeoutMs: Long = AckManager.DEFAULT_TIMEOUT_MS,
    private val maxRetries: Int = AckManager.DEFAULT_MAX_RETRIES,
    private val transport: Transport = BluetoothTransport(context.applicationContext),
    private val finalConfirmationTimeoutMs: Long = DEFAULT_FINAL_CONFIRMATION_TIMEOUT_MS,
    val incomingFileDirectory: File = defaultIncomingFileDirectory(context)
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val protocolMutex = Mutex()
    private val stateMachine = ConnectionStateMachine()
    private val messageIds = MessageIdGenerator()
    private val ackTimeoutMs = ackTimeoutMs
    private val ackManager = AckManager(ackTimeoutMs = ackTimeoutMs, maxRetries = maxRetries)
    private val deliveredMessageIds = RecentMessageIds()

    /** How often the retry loop checks for missing ACKs. */
    private val retryPollIntervalMs = minOf(RETRY_POLL_INTERVAL_MS, ackTimeoutMs)

    private val _discoveredPeers = MutableStateFlow<List<Peer>>(emptyList())
    val discoveredPeers: StateFlow<List<Peer>> = _discoveredPeers.asStateFlow()

    val connectionState: StateFlow<ConnectionState> = stateMachine.state
    val isAdvertising: StateFlow<Boolean> = transport.isAdvertising

    private val _events = MutableSharedFlow<DirectConnectEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<DirectConnectEvent> = _events.asSharedFlow()

    private var discoveryJob: Job? = null
    private var ackJob: Job? = null
    private var isInitiator = false
    private var handshakeStep = HandshakeStep.NONE
    private var remotePeer: Peer? = null

    /** Transport address of the socket that is currently attached, from LinkReady. */
    private var linkAddress: String? = null

    /** True from the moment a local disconnect starts until a new link is attached. */
    @Volatile private var closedByUs = false

    private var keyExchange: KeyExchange? = null
    private var sessionKeys: SessionKeys? = null
    private var secureChannel: SecureChannel? = null
    private var localSecurityConfirmed = false
    private var remoteSecurityConfirmed = false

    private var outgoingTransfer: OutgoingFileTransfer? = null
    private var incomingTransfer: IncomingFileTransfer? = null

    private enum class HandshakeStep {
        NONE,
        WAIT_ACCEPT,
        WAIT_HELLO,
        WAIT_DEVICE_INFO,
        WAIT_CAPABILITIES,
        WAIT_KEY_EXCHANGE,
        WAIT_SECURITY_APPROVAL,
        DONE
    }

    init {
        scope.launch {
            transport.incomingPackets.collect { packet ->
                protocolMutex.withLock { processPacketLocked(packet) }
            }
        }
        scope.launch {
            transport.linkEvents.collect { event ->
                protocolMutex.withLock { handleLinkEventLocked(event) }
            }
        }
    }

    fun requiredBluetoothPermissions(): Array<String> = BluetoothSupport.requiredPermissions()

    fun hasBluetoothPermissions(): Boolean = BluetoothSupport.hasRequiredPermissions(appContext)

    fun isBluetoothEnabled(): Boolean = BluetoothSupport.adapter(appContext)?.isEnabled == true

    fun startAdvertising() {
        val error = transport.verifyReady()
        if (error != null) {
            reportError(error)
            return
        }
        transport.startAdvertising()
        DcLog.i("advertising requested")
    }

    fun stopAdvertising() {
        transport.stopAdvertising()
    }

    fun startDiscovery() {
        val error = transport.verifyReady()
        if (error != null) {
            reportError(error)
            return
        }
        discoveryJob?.cancel()
        _discoveredPeers.value = emptyList()
        stateMachine.startDiscovery()
        DcLog.i("discovery started")
        discoveryJob = scope.launch {
            try {
                transport.discover().collect { peer ->
                    addDiscoveredPeer(peer)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (security: SecurityException) {
                reportError(DirectConnectError.PermissionDenied)
            } catch (error: Exception) {
                reportError(DirectConnectError.Unknown(error.message ?: "Discovery failed", error))
            }
        }
    }

    fun stopDiscovery() {
        stopDiscoveryInternal()
    }

    fun connect(peer: Peer, transportType: TransportType = TransportType.AUTO) {
        val selected = selectTransport(peer, transportType)
        if (selected != TransportType.BLUETOOTH) {
            reportError(
                DirectConnectError.NotImplemented("connect() over $selected is not implemented yet"),
                peer
            )
            return
        }
        if (hasActiveSession()) {
            reportError(DirectConnectError.AlreadyConnected, peer)
            return
        }

        val error = transport.verifyReady()
        if (error != null) {
            reportError(error, peer)
            return
        }

        stopDiscoveryInternal()
        stateMachine.connectingTransport(peer, TransportType.BLUETOOTH)
        scope.launch {
            try {
                transport.connect(peer)
                protocolMutex.withLock {
                    isInitiator = true
                    remotePeer = peer
                    sendPacketLocked(
                        MessageType.CONNECTION_REQUEST,
                        HandshakeCodec.encodePeerInfo(localPeer)
                    )
                    handshakeStep = HandshakeStep.WAIT_ACCEPT
                    stateMachine.awaitingApproval(peer)
                    DcLog.i("connection request sent to ${peer.displayName}")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (security: SecurityException) {
                reportError(DirectConnectError.PermissionDenied, peer)
            } catch (failure: Exception) {
                reportError(mapConnectFailure(failure), peer)
            }
        }
    }

    fun acceptConnection(peer: Peer) {
        scope.launch {
            protocolMutex.withLock {
                if (connectionState.value !is ConnectionState.AwaitingApproval) {
                    emit(DirectConnectEvent.Error(DirectConnectError.Unknown("No pending connection to accept")))
                    return@withLock
                }
                isInitiator = false
                remotePeer = peer
                runProtocolStepLocked {
                    sendPacketLocked(MessageType.CONNECTION_ACCEPT, ByteArray(0))
                    handshakeStep = HandshakeStep.WAIT_HELLO
                    stateMachine.handshaking(peer)
                    DcLog.i("accepted ${peer.displayName}")
                }
            }
        }
    }

    /**
     * Rejecting is a normal local outcome, not a local error: the session simply ends.
     * The peer that asked to connect is the one that receives ConnectionRejected.
     */
    fun rejectConnection(peer: Peer) {
        scope.launch {
            protocolMutex.withLock {
                if (connectionState.value !is ConnectionState.AwaitingApproval) {
                    emit(DirectConnectEvent.Error(DirectConnectError.Unknown("No pending connection to reject")))
                    return@withLock
                }
                closedByUs = true
                try {
                    sendPacketLocked(MessageType.CONNECTION_REJECT, ByteArray(0))
                } catch (_: Exception) {
                    // The peer may already be gone; the session ends either way.
                }
                endSessionLocked(peer, "Connection rejected")
                DcLog.i("rejected ${peer.displayName}")
            }
        }
    }

    fun disconnect() {
        val peer = connectedPeer() ?: remotePeer
        closedByUs = true
        stateMachine.disconnected(peer, DISCONNECTED_BY_LOCAL_USER)
        emit(DirectConnectEvent.Disconnected(peer, DISCONNECTED_BY_LOCAL_USER))
        DcLog.i("disconnected")
        scope.launch {
            protocolMutex.withLock {
                try {
                    sendPacketLocked(MessageType.DISCONNECT, ByteArray(0))
                } catch (_: Exception) {
                    // Best-effort notice; we are closing regardless.
                }
                clearSessionLocked()
                transport.disconnect()
            }
        }
    }

    fun sendMessage(message: String) {
        send(message.toByteArray(StandardCharsets.UTF_8))
    }

    fun send(data: ByteArray) {
        if (connectionState.value !is ConnectionState.Connected) {
            emit(DirectConnectEvent.Error(DirectConnectError.ConnectionLost))
            return
        }
        scope.launch {
            protocolMutex.withLock {
                runProtocolStepLocked {
                    sendPacketLocked(MessageType.MESSAGE, data)
                }
            }
        }
    }

    /**
     * Called by the application once the user has compared the code from
     * [DirectConnectEvent.SecurityVerificationRequired] with the other device.
     */
    fun confirmSecurity() {
        scope.launch {
            protocolMutex.withLock {
                if (sessionKeys == null || connectionState.value !is ConnectionState.SecuringSession) {
                    emit(DirectConnectEvent.Error(DirectConnectError.Unknown("No security code to confirm")))
                    return@withLock
                }
                if (localSecurityConfirmed) return@withLock
                localSecurityConfirmed = true
                DcLog.i("[SEC] local user confirmed the verification code")
                runProtocolStepLocked {
                    sendPacketLocked(MessageType.SECURE_CONFIRM, ByteArray(0))
                    activateSecureSessionIfReady()
                }
            }
        }
    }

    fun rejectSecurity() {
        scope.launch {
            protocolMutex.withLock {
                if (connectionState.value !is ConnectionState.SecuringSession) {
                    emit(DirectConnectEvent.Error(DirectConnectError.Unknown("No security code to reject")))
                    return@withLock
                }
                closedByUs = true
                try {
                    sendPacketLocked(MessageType.SECURE_REJECT, ByteArray(0))
                } catch (_: Exception) {
                    // The peer may already be gone; the session ends either way.
                }
                DcLog.i("[SEC] local user rejected the verification code")
                val peer = remotePeer
                reportError(DirectConnectError.SecurityVerificationRejected, peer)
                clearSessionLocked()
                transport.disconnect()
            }
        }
    }

    /** Sends a file chosen with the system picker. The app keeps the read permission. */
    fun sendFile(uri: Uri) {
        val source = try {
            UriFileSource(appContext, uri)
        } catch (error: Exception) {
            DcLog.e("[FILE] cannot read the selected file", error)
            emit(DirectConnectEvent.Error(DirectConnectError.FileNotReadable))
            return
        }
        sendFile(source)
    }

    fun sendFile(source: FileSource) {
        if (secureChannel == null || connectionState.value !is ConnectionState.Connected) {
            emit(DirectConnectEvent.Error(DirectConnectError.SecureSessionRequired))
            return
        }
        if (outgoingTransfer != null) {
            emit(DirectConnectEvent.Error(DirectConnectError.TransferAlreadyInProgress))
            return
        }

        val transfer = OutgoingFileTransfer(UUID.randomUUID(), source)
        outgoingTransfer = transfer
        transfer.job = scope.launch {
            try {
                runOutgoingTransfer(transfer)
            } catch (timeout: TimeoutCancellationException) {
                // A chunk was never acknowledged, often because the receiver already gave up.
                DcLog.e("[FILE] a chunk was never acknowledged")
                failOutgoingTransfer(transfer, transferFailure(transfer, DirectConnectError.DeliveryFailed))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                DcLog.e("[FILE] transfer failed", error)
                failOutgoingTransfer(transfer, transferFailure(transfer, mapTransferFailure(error)))
            }
        }
    }

    fun close() {
        closedByUs = true
        discoveryJob?.cancel()
        ackJob?.cancel()
        stopAdvertising()
        scope.cancel()
        transport.close()
    }

    /** Test hook: how many packets are still waiting for an ACK. */
    internal fun pendingAckCount(): Int = ackManager.pendingCount()

    /** Test hook: the sender state, which only reaches Completed after FILE_RECEIVED. */
    internal fun outgoingTransferState(): OutgoingFileTransfer.State? = outgoingTransfer?.state

    /**
     * One packet handler must never kill the collector, so every failure is turned
     * into an SDK error and a lost link ends the session cleanly.
     */
    private suspend fun processPacketLocked(packet: Packet) {
        try {
            val opened = openIfProtected(packet) ?: return
            handlePacketLocked(opened)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (io: IOException) {
            DcLog.e("link failed while handling ${packet.messageType}", io)
            handleLinkLostLocked()
        } catch (error: Exception) {
            DcLog.e("failed to handle ${packet.messageType}", error)
            reportError(
                DirectConnectError.Unknown(error.message ?: "Failed to handle ${packet.messageType}", error),
                remotePeer
            )
        }
    }

    private suspend fun handlePacketLocked(packet: Packet) {
        when (packet.messageType) {
            MessageType.CONNECTION_REQUEST -> onConnectionRequest(packet)
            MessageType.CONNECTION_ACCEPT -> onConnectionAccept()
            MessageType.CONNECTION_REJECT -> onConnectionReject()
            MessageType.HELLO -> onHello(packet)
            MessageType.DEVICE_INFO -> onDeviceInfo(packet)
            MessageType.CAPABILITIES -> onCapabilities(packet)
            MessageType.MESSAGE -> onMessage(packet)
            MessageType.ACK -> onAck(packet)
            MessageType.FILE_START -> onFileStart(packet)
            MessageType.FILE_CHUNK -> onFileChunk(packet)
            MessageType.FILE_END -> onFileEnd(packet)
            MessageType.FILE_RECEIVED -> onFileReceived(packet)
            MessageType.FILE_FAILED -> onFileFailed(packet)
            MessageType.KEY_EXCHANGE -> onKeyExchange(packet)
            MessageType.SECURE_CONFIRM -> onSecureConfirm()
            MessageType.SECURE_REJECT -> onSecureReject()
            MessageType.ERROR -> onRemoteError(packet)
            MessageType.DISCONNECT -> onRemoteDisconnect()
            else -> DcLog.i("ignored packet ${packet.messageType}")
        }
    }

    private suspend fun onConnectionRequest(packet: Packet) {
        val info = try {
            HandshakeCodec.decodePeerInfo(packet.payload)
        } catch (error: MalformedPacketException) {
            reportError(DirectConnectError.Unknown(error.message ?: "Bad connection request"))
            transport.disconnect()
            return
        }
        val peer = info.toPeer(linkAddress)
        if (info.protocolVersion != ProtocolConstants.PROTOCOL_VERSION) {
            handleProtocolMismatch(peer)
            return
        }
        remotePeer = peer
        handshakeStep = HandshakeStep.WAIT_ACCEPT
        isInitiator = false
        stateMachine.awaitingApproval(peer)
        DcLog.i("connection request received from ${peer.displayName}")
        emit(DirectConnectEvent.ConnectionRequested(peer))
    }

    private suspend fun onConnectionAccept() {
        val peer = remotePeer ?: return
        if (!isInitiator || handshakeStep != HandshakeStep.WAIT_ACCEPT) {
            return
        }
        DcLog.i("accepted")
        stateMachine.handshaking(peer)
        handshakeStep = HandshakeStep.WAIT_HELLO
        sendPacketLocked(MessageType.HELLO, HandshakeCodec.encodeHello())
    }

    private suspend fun onConnectionReject() {
        val peer = remotePeer
        DcLog.i("rejected")
        reportError(DirectConnectError.ConnectionRejected, peer)
        clearSessionLocked()
        transport.disconnect()
    }

    private suspend fun onHello(packet: Packet) {
        val version = try {
            HandshakeCodec.decodeHello(packet.payload)
        } catch (_: MalformedPacketException) {
            handleProtocolMismatch(remotePeer)
            return
        }
        if (version != ProtocolConstants.PROTOCOL_VERSION) {
            handleProtocolMismatch(remotePeer)
            return
        }
        val peer = remotePeer ?: return
        stateMachine.handshaking(peer)
        handshakeStep = HandshakeStep.WAIT_DEVICE_INFO
        if (isInitiator) {
            sendPacketLocked(MessageType.DEVICE_INFO, HandshakeCodec.encodePeerInfo(localPeer))
        } else {
            sendPacketLocked(MessageType.HELLO, HandshakeCodec.encodeHello())
        }
    }

    private suspend fun onDeviceInfo(packet: Packet) {
        val info = HandshakeCodec.decodePeerInfo(packet.payload)
        remotePeer = info.toPeer(linkAddress).copy(
            capabilities = remotePeer?.capabilities ?: emptySet()
        )
        handshakeStep = HandshakeStep.WAIT_CAPABILITIES
        if (isInitiator) {
            sendPacketLocked(
                MessageType.CAPABILITIES,
                HandshakeCodec.encodeCapabilities(localPeer.capabilities)
            )
        } else {
            sendPacketLocked(MessageType.DEVICE_INFO, HandshakeCodec.encodePeerInfo(localPeer))
        }
    }

    private suspend fun onCapabilities(packet: Packet) {
        val capabilities = HandshakeCodec.decodeCapabilities(packet.payload)
        remotePeer = remotePeer?.copy(capabilities = capabilities)
        if (!isInitiator) {
            sendPacketLocked(
                MessageType.CAPABILITIES,
                HandshakeCodec.encodeCapabilities(localPeer.capabilities)
            )
        }
        beginSecuringSession()
    }

    /**
     * A retransmitted MESSAGE (the first ACK was lost) is ACKed again but is not
     * delivered to the application a second time.
     */
    private suspend fun onMessage(packet: Packet) {
        if (deliveredMessageIds.markSeen(packet.messageId)) {
            val text = packet.payload.toString(StandardCharsets.UTF_8)
            emit(DirectConnectEvent.MessageReceived(remotePeer, text, packet.payload))
        } else {
            DcLog.i("duplicate MESSAGE id=${packet.messageId} not delivered again")
        }
        sendAck(packet.messageId)
    }

    private fun onAck(packet: Packet) {
        val matched = ackManager.handleAck(packet.messageId)
        DcLog.i("ACK received id=${packet.messageId} matched=$matched")
        outgoingTransfer?.onPacketAcknowledged(packet.messageId)
    }

    private suspend fun onRemoteError(packet: Packet) {
        val detail = packet.payload.toString(StandardCharsets.UTF_8)
        val error = if (detail.contains("PROTOCOL_VERSION_MISMATCH")) {
            DirectConnectError.ProtocolVersionMismatch
        } else {
            DirectConnectError.Unknown(detail.ifBlank { "Remote protocol error" })
        }
        reportError(error, remotePeer)
        clearSessionLocked()
        transport.disconnect()
    }

    private suspend fun onRemoteDisconnect() {
        val peer = remotePeer
        endSessionLocked(peer, "Remote disconnected")
        DcLog.i("disconnected")
    }

    private suspend fun handleLinkEventLocked(event: LinkEvent) {
        when (event) {
            is LinkEvent.LinkReady -> {
                linkAddress = event.remoteAddress
                closedByUs = false
                DcLog.i("transport connected")
            }
            LinkEvent.LinkClosed -> handleLinkLostLocked()
            is LinkEvent.LinkFailed -> {
                reportError(event.error, remotePeer)
                clearSessionLocked()
            }
        }
    }

    /** The socket went away without a local disconnect and without a DISCONNECT packet. */
    private suspend fun handleLinkLostLocked() {
        if (closedByUs) return
        val active = connectionState.value
        if (active is ConnectionState.Idle ||
            active is ConnectionState.Disconnected ||
            active is ConnectionState.Error
        ) {
            return
        }
        val peer = remotePeer
        clearSessionLocked()
        transport.disconnect()
        reportError(DirectConnectError.ConnectionLost, peer)
    }

    private suspend fun handleProtocolMismatch(peer: Peer?) {
        try {
            sendPacketLocked(
                MessageType.ERROR,
                HandshakeCodec.encodeError("PROTOCOL_VERSION_MISMATCH")
            )
        } catch (_: Exception) {
            // Best-effort notice before closing.
        }
        reportError(DirectConnectError.ProtocolVersionMismatch, peer)
        clearSessionLocked()
        transport.disconnect()
    }

    private suspend fun beginSecuringSession() {
        val peer = remotePeer ?: return
        stateMachine.securingSession(peer)
        handshakeStep = HandshakeStep.WAIT_KEY_EXCHANGE
        val exchange = KeyExchange()
        keyExchange = exchange
        DcLog.i("[SEC] ECDH key pair generated")
        sendPacketLocked(MessageType.KEY_EXCHANGE, exchange.publicKey)
    }

    private suspend fun onKeyExchange(packet: Packet) {
        val exchange = keyExchange
        if (exchange == null || handshakeStep != HandshakeStep.WAIT_KEY_EXCHANGE) {
            failSecurity(DirectConnectError.KeyExchangeFailed)
            return
        }
        DcLog.i("[SEC] remote public key received")
        val keys = try {
            val sharedSecret = exchange.computeSharedSecret(packet.payload)
            KeyDerivation.deriveSessionKeys(
                sharedSecret = sharedSecret,
                initiatorPublicKey = if (isInitiator) exchange.publicKey else packet.payload,
                responderPublicKey = if (isInitiator) packet.payload else exchange.publicKey,
                isInitiator = isInitiator
            )
        } catch (error: Exception) {
            DcLog.e("[SEC] key derivation failed", error)
            failSecurity(DirectConnectError.KeyExchangeFailed)
            return
        }
        exchange.destroy()
        keyExchange = null
        sessionKeys = keys
        handshakeStep = HandshakeStep.WAIT_SECURITY_APPROVAL
        DcLog.i("[SEC] session keys derived")
        DcLog.i("[SEC] verification code ready")
        emit(DirectConnectEvent.SecurityVerificationRequired(remotePeer ?: return, keys.verificationCode))
    }

    private suspend fun onSecureConfirm() {
        if (sessionKeys == null) {
            failSecurity(DirectConnectError.KeyExchangeFailed)
            return
        }
        remoteSecurityConfirmed = true
        DcLog.i("[SEC] remote peer confirmed the verification code")
        activateSecureSessionIfReady()
    }

    private suspend fun onSecureReject() {
        DcLog.i("[SEC] remote peer rejected the verification code")
        failSecurity(DirectConnectError.SecurityVerificationRejected)
    }

    /** Both users have compared the same code, so application traffic can be encrypted. */
    private fun activateSecureSessionIfReady() {
        if (!localSecurityConfirmed || !remoteSecurityConfirmed) return
        val keys = sessionKeys ?: return
        secureChannel = SecureChannel(keys)
        sessionKeys = null
        DcLog.i("[SEC] secure session confirmed")
        markConnected()
    }

    private suspend fun failSecurity(error: DirectConnectError) {
        val peer = remotePeer
        reportError(error, peer)
        clearSessionLocked()
        transport.disconnect()
    }

    private fun markConnected() {
        val peer = remotePeer ?: return
        handshakeStep = HandshakeStep.DONE
        stateMachine.connected(peer)
        val session = DirectConnectSession(
            sessionId = UUID.randomUUID().toString(),
            localPeer = localPeer,
            remotePeer = peer,
            transportType = TransportType.BLUETOOTH,
            connectionTime = System.currentTimeMillis()
        )
        startAckRetryLoop()
        DcLog.i("handshake complete")
        emit(DirectConnectEvent.Connected(session))
    }

    private fun startAckRetryLoop() {
        ackJob?.cancel()
        ackJob = scope.launch {
            while (isActive) {
                delay(retryPollIntervalMs)
                for (result in ackManager.processTimeouts()) {
                    when (result) {
                        is AckResult.Retry -> {
                            DcLog.i("retry messageId=${result.packet.messageId} attempt=${result.attempt}")
                            try {
                                transport.send(PacketEncoder.encode(result.packet))
                            } catch (error: Exception) {
                                DcLog.e("retry send failed", error)
                            }
                        }
                        is AckResult.Failed -> {
                            DcLog.i("delivery failed messageId=${result.packet.messageId}")
                            outgoingTransfer?.onPacketDeliveryFailed(result.packet.messageId)
                            emit(DirectConnectEvent.Error(DirectConnectError.DeliveryFailed))
                        }
                    }
                }
            }
        }
    }

    /**
     * Protected traffic is only accepted through the secure channel. Before the keys
     * exist there is nothing to decrypt with, so only a plaintext DISCONNECT is honoured
     * and application data in the clear is refused.
     *
     * @return the plaintext packet, or null if the session was ended because of it.
     */
    private suspend fun openIfProtected(packet: Packet): Packet? {
        if (packet.messageType !in MessageType.PROTECTED_BY_SECURE_SESSION) return packet
        val channel = secureChannel
        if (channel == null) {
            if (packet.messageType == MessageType.DISCONNECT) return packet
            DcLog.e("[SEC] ${packet.messageType} arrived without a secure session")
            failSecurity(DirectConnectError.SecureSessionRequired)
            return null
        }
        return try {
            DcLog.i("[RX] encrypted ${packet.messageType} id=${packet.messageId}")
            channel.decrypt(packet)
        } catch (replay: ReplayDetectedException) {
            DcLog.e("[SEC] ${replay.message}")
            failSecurity(DirectConnectError.ReplayDetected)
            null
        } catch (failure: DecryptionFailedException) {
            DcLog.e("[SEC] ${failure.message}")
            failSecurity(DirectConnectError.DecryptionFailed)
            null
        }
    }

    /** An ACK echoes the messageId it acknowledges, so it cannot allocate a new one. */
    private suspend fun sendAck(messageId: Long) {
        dispatchLocked(
            Packet(
                protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
                messageType = MessageType.ACK,
                messageId = messageId,
                payload = ByteArray(0)
            )
        )
    }

    private suspend fun sendPacketLocked(type: MessageType, payload: ByteArray): Long =
        dispatchLocked(
            Packet(
                protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
                messageType = type,
                messageId = messageIds.next(),
                payload = payload
            )
        )

    /**
     * The single outgoing path. A protected packet is encrypted exactly once here, and the
     * encrypted packet is what gets tracked for ACK retries, so a retransmission re-sends
     * identical bytes and can never encrypt again under the same nonce.
     */
    private suspend fun dispatchLocked(plaintext: Packet): Long {
        val channel = secureChannel
        val packet = if (channel != null && plaintext.messageType in MessageType.PROTECTED_BY_SECURE_SESSION) {
            DcLog.i("[TX] encrypted ${plaintext.messageType} id=${plaintext.messageId}")
            channel.encrypt(plaintext)
        } else {
            DcLog.i("packet sent ${plaintext.messageType} id=${plaintext.messageId}")
            plaintext
        }
        ackManager.trackOutgoing(packet)
        transport.send(PacketEncoder.encode(packet))
        return packet.messageId
    }

    /** Runs one outgoing protocol step, turning a dead link into a clean disconnect. */
    private suspend fun runProtocolStepLocked(step: suspend () -> Unit) {
        try {
            step()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (io: IOException) {
            handleLinkLostLocked()
        } catch (error: Exception) {
            reportError(DirectConnectError.Unknown(error.message ?: "Send failed", error), remotePeer)
        }
    }

    /** Ends the session and reports it as a normal disconnect rather than an error. */
    private suspend fun endSessionLocked(peer: Peer?, reason: String) {
        clearSessionLocked()
        transport.disconnect()
        stateMachine.disconnected(peer, reason)
        emit(DirectConnectEvent.Disconnected(peer, reason))
    }

    private fun clearSessionLocked() {
        abandonTransfers(DirectConnectError.ConnectionLost)
        ackJob?.cancel()
        ackJob = null
        ackManager.clear()
        deliveredMessageIds.clear()
        keyExchange?.destroy()
        keyExchange = null
        secureChannel?.destroy()
        secureChannel = null
        sessionKeys = null
        localSecurityConfirmed = false
        remoteSecurityConfirmed = false
        handshakeStep = HandshakeStep.NONE
        isInitiator = false
        remotePeer = null
        linkAddress = null
    }

    // ---------- file transfer ----------

    /**
     * Sends one file: metadata, then one chunk at a time waiting for each packet ACK, then
     * FILE_END. The transfer is only Completed once the receiver sends FILE_RECEIVED.
     */
    private suspend fun runOutgoingTransfer(transfer: OutgoingFileTransfer) {
        val source = transfer.source
        emit(
            DirectConnectEvent.TransferStarted(
                transferId = transfer.transferId.toString(),
                fileName = source.name,
                totalBytes = source.size,
                outgoing = true
            )
        )

        val hash = try {
            FileTransferCodec.sha256(source.openStream())
        } catch (error: IOException) {
            DcLog.e("[FILE] cannot read the source file", error)
            failOutgoingTransfer(transfer, DirectConnectError.FileNotReadable)
            return
        }
        val metadata = FileMetadata(
            transferId = transfer.transferId,
            fileName = source.name,
            fileSize = source.size,
            chunkSize = FileTransferCodec.CHUNK_SIZE,
            totalChunks = FileTransferCodec.totalChunks(source.size, FileTransferCodec.CHUNK_SIZE),
            sha256 = hash
        )
        transfer.metadata = metadata

        DcLog.i("[FILE] start transfer id=${shortId(transfer.transferId)} name=${source.name} size=${source.size}")
        protocolMutex.withLock {
            sendPacketLocked(MessageType.FILE_START, FileTransferCodec.encodeFileStart(metadata))
        }
        transfer.state = OutgoingFileTransfer.State.Sending

        source.openStream().use { input ->
            val buffer = ByteArray(metadata.chunkSize)
            for (index in 0 until metadata.totalChunks) {
                val read = readChunk(input, buffer)
                if (read <= 0) throw IOException("The source file ended after ${transfer.bytesSent} bytes")
                sendChunkAndWaitForAck(transfer, index, buffer, read)
                transfer.bytesSent += read
                DcLog.i("[FILE] chunk ${index + 1}/${metadata.totalChunks} acknowledged")
                emit(
                    DirectConnectEvent.TransferProgress(
                        transferId = transfer.transferId.toString(),
                        fileName = source.name,
                        bytesTransferred = transfer.bytesSent,
                        totalBytes = metadata.fileSize
                    )
                )
            }
        }

        protocolMutex.withLock {
            sendPacketLocked(MessageType.FILE_END, FileTransferCodec.encodeTransferId(transfer.transferId))
        }
        transfer.state = OutgoingFileTransfer.State.WaitingForReceiverConfirmation
        DcLog.i("[FILE] all chunks acknowledged, waiting for the receiver to confirm the file")

        val confirmation = withTimeoutOrNull(finalConfirmationTimeoutMs) {
            transfer.receiverConfirmation.await()
        }
        when {
            confirmation == null -> {
                DcLog.e("[FILE] the receiver never confirmed the file")
                failOutgoingTransfer(transfer, DirectConnectError.FinalConfirmationTimeout)
            }
            confirmation.failure != null -> {
                DcLog.e("[FILE] the receiver rejected the file: ${confirmation.failure}")
                failOutgoingTransfer(
                    transfer,
                    DirectConnectError.TransferRejectedByPeer(confirmation.failure.name)
                )
            }
            else -> {
                transfer.state = OutgoingFileTransfer.State.Completed
                outgoingTransfer = null
                DcLog.i("[FILE] transfer completed")
                emit(
                    DirectConnectEvent.TransferCompleted(
                        transferId = transfer.transferId.toString(),
                        fileName = source.name,
                        savedPath = null
                    )
                )
            }
        }
    }

    /**
     * One chunk is encrypted once and then retried by the existing ACK mechanism, so a
     * retransmission re-sends identical bytes and never reuses an AES-GCM nonce.
     */
    private suspend fun sendChunkAndWaitForAck(
        transfer: OutgoingFileTransfer,
        index: Int,
        buffer: ByteArray,
        length: Int
    ) {
        val payload = FileTransferCodec.encodeFileChunk(transfer.transferId, index, buffer, length)
        val acknowledged = CompletableDeferred<Unit>()
        protocolMutex.withLock {
            transfer.awaitedChunkAck = acknowledged
            transfer.awaitedChunkMessageId = sendPacketLocked(MessageType.FILE_CHUNK, payload)
        }
        withTimeout(ackTimeoutMs * (maxRetries + 2)) { acknowledged.await() }
        transfer.awaitedChunkAck = null
        transfer.awaitedChunkMessageId = null
    }

    private suspend fun onFileStart(packet: Packet) {
        val metadata = try {
            FileTransferCodec.decodeFileStart(packet.payload)
        } catch (error: MalformedPacketException) {
            DcLog.e("[FILE] malformed FILE_START: ${error.message}")
            sendPacketLocked(
                MessageType.FILE_FAILED,
                FileTransferCodec.encodeFileFailed(UUID(0, 0), FileFailureReason.MALFORMED_START)
            )
            return
        }
        if (incomingTransfer != null) {
            DcLog.e("[FILE] another incoming transfer is already active")
            sendFileFailedLocked(metadata.transferId, FileFailureReason.REJECTED)
            return
        }

        val transfer = IncomingFileTransfer(metadata, incomingFileDirectory)
        val openFailure = transfer.open()
        if (openFailure != null) {
            DcLog.e("[FILE] cannot create the destination file")
            sendFileFailedLocked(metadata.transferId, openFailure)
            emitTransferFailed(metadata.transferId.toString(), metadata.fileName, DirectConnectError.FileWriteFailed)
            return
        }

        incomingTransfer = transfer
        DcLog.i("[FILE] start transfer id=${shortId(metadata.transferId)} name=${metadata.fileName} size=${metadata.fileSize}")
        emit(
            DirectConnectEvent.TransferStarted(
                transferId = metadata.transferId.toString(),
                fileName = metadata.fileName,
                totalBytes = metadata.fileSize,
                outgoing = false
            )
        )
    }

    private suspend fun onFileChunk(packet: Packet) {
        val chunk = FileTransferCodec.decodeFileChunk(packet.payload)
        val transfer = incomingTransfer
        if (transfer == null || transfer.metadata.transferId != chunk.transferId) {
            sendFileFailedLocked(chunk.transferId, FileFailureReason.UNKNOWN_TRANSFER)
            return
        }

        when (val outcome = transfer.writeChunk(chunk.chunkIndex, chunk.data)) {
            IncomingFileTransfer.ChunkOutcome.Written -> {
                sendAck(packet.messageId)
                emit(
                    DirectConnectEvent.TransferProgress(
                        transferId = chunk.transferId.toString(),
                        fileName = transfer.metadata.fileName,
                        bytesTransferred = transfer.bytesWritten,
                        totalBytes = transfer.metadata.fileSize
                    )
                )
            }
            IncomingFileTransfer.ChunkOutcome.Duplicate -> {
                DcLog.i("[FILE] chunk ${chunk.chunkIndex} already written, acknowledging again")
                sendAck(packet.messageId)
            }
            is IncomingFileTransfer.ChunkOutcome.Failed -> {
                DcLog.e("[FILE] chunk ${chunk.chunkIndex} rejected: ${outcome.reason}")
                failIncomingTransferLocked(transfer, outcome.reason)
            }
        }
    }

    /**
     * FILE_END only means the sender finished transmitting. The file is verified first and
     * FILE_RECEIVED is sent afterwards, so the sender learns the file really arrived.
     */
    private suspend fun onFileEnd(packet: Packet) {
        val transferId = FileTransferCodec.decodeTransferId(packet.payload)
        val transfer = incomingTransfer
        if (transfer == null || transfer.metadata.transferId != transferId) {
            sendFileFailedLocked(transferId, FileFailureReason.UNKNOWN_TRANSFER)
            return
        }

        scope.launch {
            DcLog.i("[FILE] receiver verifying SHA-256")
            val failure = transfer.verify()
            protocolMutex.withLock {
                if (incomingTransfer !== transfer) return@withLock
                incomingTransfer = null
                if (failure == null) {
                    DcLog.i("[FILE] FILE_RECEIVED")
                    sendPacketLocked(
                        MessageType.FILE_RECEIVED,
                        FileTransferCodec.encodeTransferId(transferId)
                    )
                    emit(
                        DirectConnectEvent.TransferCompleted(
                            transferId = transferId.toString(),
                            fileName = transfer.metadata.fileName,
                            savedPath = transfer.destination.absolutePath
                        )
                    )
                } else {
                    DcLog.e("[FILE] verification failed: $failure")
                    sendFileFailedLocked(transferId, failure)
                    transfer.abortAndDelete()
                    emitTransferFailed(
                        transferId.toString(),
                        transfer.metadata.fileName,
                        DirectConnectError.FileIntegrityMismatch
                    )
                }
            }
        }
    }

    private fun onFileReceived(packet: Packet) {
        val transferId = FileTransferCodec.decodeTransferId(packet.payload)
        val transfer = outgoingTransfer ?: return
        if (transfer.transferId != transferId) return
        transfer.onReceiverAnswered(null)
    }

    private fun onFileFailed(packet: Packet) {
        val transferId = FileTransferCodec.decodeTransferId(packet.payload)
        val reason = try {
            FileTransferCodec.decodeFileFailedReason(packet.payload)
        } catch (_: MalformedPacketException) {
            FileFailureReason.REJECTED
        }
        val transfer = outgoingTransfer ?: return
        if (transfer.transferId != transferId) return
        DcLog.e("[FILE] the receiver reported $reason")
        transfer.onReceiverAnswered(reason)
    }

    private suspend fun sendFileFailedLocked(transferId: UUID, reason: FileFailureReason) {
        try {
            sendPacketLocked(
                MessageType.FILE_FAILED,
                FileTransferCodec.encodeFileFailed(transferId, reason)
            )
        } catch (_: Exception) {
            // The link may already be gone; the transfer ends either way.
        }
    }

    private suspend fun failIncomingTransferLocked(
        transfer: IncomingFileTransfer,
        reason: FileFailureReason
    ) {
        val metadata = transfer.metadata
        sendFileFailedLocked(metadata.transferId, reason)
        transfer.abortAndDelete()
        incomingTransfer = null
        emitTransferFailed(
            metadata.transferId.toString(),
            metadata.fileName,
            DirectConnectError.FileWriteFailed
        )
    }

    private fun failOutgoingTransfer(transfer: OutgoingFileTransfer, error: DirectConnectError) {
        transfer.state = OutgoingFileTransfer.State.Failed
        if (outgoingTransfer === transfer) outgoingTransfer = null
        emitTransferFailed(transfer.transferId.toString(), transfer.source.name, error)
    }

    /** Called when the session ends: no file handle may be left open and nothing half written. */
    private fun abandonTransfers(error: DirectConnectError) {
        outgoingTransfer?.let { transfer ->
            outgoingTransfer = null
            transfer.cancel()
            DcLog.i("[FILE] outgoing transfer abandoned")
            emitTransferFailed(transfer.transferId.toString(), transfer.source.name, error)
        }
        incomingTransfer?.let { transfer ->
            incomingTransfer = null
            transfer.abortAndDelete()
            DcLog.i("[FILE] incoming transfer abandoned")
            emitTransferFailed(
                transfer.metadata.transferId.toString(),
                transfer.metadata.fileName,
                error
            )
        }
    }

    private fun emitTransferFailed(transferId: String, fileName: String, error: DirectConnectError) {
        emit(DirectConnectEvent.TransferFailed(transferId, fileName, error))
    }

    /** A failure the receiver already explained beats whatever the sender noticed locally. */
    private fun transferFailure(
        transfer: OutgoingFileTransfer,
        fallback: DirectConnectError
    ): DirectConnectError {
        val reported = transfer.receiverFailure
        return if (reported != null) DirectConnectError.TransferRejectedByPeer(reported.name) else fallback
    }

    private fun mapTransferFailure(error: Exception): DirectConnectError = when (error) {
        is ChunkDeliveryFailedException -> DirectConnectError.DeliveryFailed
        is IOException -> DirectConnectError.FileNotReadable
        else -> DirectConnectError.Unknown(error.message ?: "File transfer failed", error)
    }

    /** Fills the buffer so every chunk except the last one is exactly chunkSize bytes. */
    private fun readChunk(input: InputStream, buffer: ByteArray): Int {
        var offset = 0
        while (offset < buffer.size) {
            val read = input.read(buffer, offset, buffer.size - offset)
            if (read == -1) break
            offset += read
        }
        return offset
    }

    private fun shortId(transferId: UUID): String = transferId.toString().take(8)

    private fun addDiscoveredPeer(peer: Peer) {
        val current = _discoveredPeers.value
        val existing = current.indexOfFirst { it.id == peer.id }
        if (existing >= 0) {
            val updated = current.toMutableList()
            updated[existing] = peer
            _discoveredPeers.value = updated
        } else {
            _discoveredPeers.value = current + peer
            emit(DirectConnectEvent.PeerDiscovered(peer))
        }
    }

    private fun stopDiscoveryInternal() {
        discoveryJob?.cancel()
        discoveryJob = null
        transport.stopDiscovery()
        stateMachine.stopDiscovery()
        DcLog.i("discovery stopped")
    }

    private fun hasActiveSession(): Boolean = when (connectionState.value) {
        is ConnectionState.ConnectingTransport,
        is ConnectionState.AwaitingApproval,
        is ConnectionState.Handshaking,
        is ConnectionState.SecuringSession,
        is ConnectionState.Connected -> true
        else -> false
    }

    private fun connectedPeer(): Peer? {
        val current = connectionState.value
        return if (current is ConnectionState.Connected) current.peer else null
    }

    private fun mapConnectFailure(failure: Exception): DirectConnectError = when (failure.message) {
        BluetoothTransport.PEER_NOT_FOUND -> DirectConnectError.PeerNotFound
        BluetoothTransport.ALREADY_CONNECTED -> DirectConnectError.AlreadyConnected
        BluetoothTransport.CONNECTION_TIMED_OUT -> DirectConnectError.ConnectionTimeout
        else -> DirectConnectError.Unknown(failure.message ?: "Connect failed", failure)
    }

    private fun reportError(error: DirectConnectError, peer: Peer? = null) {
        DcLog.e(error.toString())
        stateMachine.error(error, peer)
        emit(DirectConnectEvent.Error(error))
    }

    private fun emit(event: DirectConnectEvent) {
        _events.tryEmit(event)
    }

    companion object {
        const val DEFAULT_FINAL_CONFIRMATION_TIMEOUT_MS = 30_000L
        private const val RETRY_POLL_INTERVAL_MS = 500L
        private const val DISCONNECTED_BY_LOCAL_USER = "Disconnected by local user"

        /**
         * App-private Downloads folder: no storage permission is needed and nothing outside
         * the app's own directory can ever be written.
         */
        fun defaultIncomingFileDirectory(context: Context): File {
            val appContext = context.applicationContext
            val downloads = try {
                appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            } catch (_: Exception) {
                null
            }
            return File(downloads ?: appContext.filesDir, "DirectConnect")
        }
    }
}
