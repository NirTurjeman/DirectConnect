package com.directconnect.sdk.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import com.directconnect.sdk.core.DcLog
import com.directconnect.sdk.error.DirectConnectError
import com.directconnect.sdk.model.Capability
import com.directconnect.sdk.model.Peer
import com.directconnect.sdk.model.PeerPlatform
import com.directconnect.sdk.model.TransportType
import com.directconnect.sdk.protocol.HandshakeCodec
import com.directconnect.sdk.protocol.MalformedPacketException
import com.directconnect.sdk.protocol.MessageType
import com.directconnect.sdk.protocol.Packet
import com.directconnect.sdk.protocol.PacketEncoder
import com.directconnect.sdk.protocol.PacketStreamReader
import com.directconnect.sdk.protocol.ProtocolConstants
import com.directconnect.sdk.protocol.ProtocolVersionMismatchException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Bluetooth Classic RFCOMM transport.
 * This class owns sockets and discovery. Protocol decisions stay in DirectConnectClient.
 */
class BluetoothTransport(
    context: Context
) : Transport {
    private val appContext = context.applicationContext
    override val type: TransportType = TransportType.BLUETOOTH

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Guards the socket and its two streams. Every open, write and close holds it. */
    private val linkLock = Any()
    private val devicesByAddress = ConcurrentHashMap<String, BluetoothDevice>()

    private val _incomingPackets = MutableSharedFlow<Packet>(extraBufferCapacity = 64)
    override val incomingPackets: SharedFlow<Packet> = _incomingPackets.asSharedFlow()

    private val _linkEvents = MutableSharedFlow<LinkEvent>(extraBufferCapacity = 16)
    override val linkEvents: SharedFlow<LinkEvent> = _linkEvents.asSharedFlow()

    private val _isAdvertising = MutableStateFlow(false)
    override val isAdvertising: StateFlow<Boolean> = _isAdvertising.asStateFlow()

    private var discoveryReceiver: BroadcastReceiver? = null
    @Volatile private var serverSocket: BluetoothServerSocket? = null
    @Volatile private var socket: BluetoothSocket? = null
    @Volatile private var inputStream: InputStream? = null
    @Volatile private var outputStream: OutputStream? = null
    private var listenJob: Job? = null
    private var readJob: Job? = null
    @Volatile private var closedByUs = false

    override fun verifyReady(): DirectConnectError? = BluetoothSupport.verifyReady(appContext)

    override fun discover(): Flow<Peer> = callbackFlow {
        val error = verifyReady()
        if (error != null) {
            close(IllegalStateException(error.message))
            return@callbackFlow
        }
        val adapter = requireAdapter()

        @SuppressLint("MissingPermission")
        fun emitDevice(device: BluetoothDevice) {
            val peer = toPeer(device)
            devicesByAddress[peer.id] = device
            DcLog.i("peer found ${peer.displayName} (${peer.id})")
            trySend(peer)
        }

        try {
            adapter.bondedDevices.forEach { emitDevice(it) }
        } catch (security: SecurityException) {
            close(security)
            return@callbackFlow
        }

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    BluetoothDevice.ACTION_FOUND -> {
                        val device = parcelDevice(intent) ?: return
                        emitDevice(device)
                    }
                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                        DcLog.i("discovery finished")
                    }
                }
            }
        }
        discoveryReceiver = receiver
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
        }
        registerDiscoveryReceiver(receiver, filter)

        DcLog.i("discovery started")
        try {
            adapter.startDiscovery()
        } catch (security: SecurityException) {
            unregisterDiscoveryReceiver()
            close(security)
            return@callbackFlow
        }

        awaitClose {
            stopDiscovery()
        }
    }

    @SuppressLint("MissingPermission")
    override fun stopDiscovery() {
        try {
            BluetoothSupport.adapter(appContext)?.cancelDiscovery()
        } catch (_: SecurityException) {
            // Already stopping; permission may have been revoked.
        }
        unregisterDiscoveryReceiver()
        DcLog.i("discovery stopped")
    }

    @SuppressLint("MissingPermission")
    override fun startAdvertising() {
        val error = verifyReady()
        if (error != null) {
            _linkEvents.tryEmit(LinkEvent.LinkFailed(error))
            return
        }
        if (listenJob?.isActive == true) {
            return
        }
        val adapter = requireAdapter()
        _isAdvertising.value = true
        listenJob = scope.launch {
            try {
                val listener = adapter.listenUsingRfcommWithServiceRecord(
                    BluetoothConstants.SERVICE_NAME,
                    BluetoothConstants.DIRECTCONNECT_SERVICE_UUID
                )
                serverSocket = listener
                DcLog.i(
                    "[RFCOMM] listener started uuid=${BluetoothConstants.DIRECTCONNECT_SERVICE_UUID} " +
                        "service=${BluetoothConstants.SERVICE_NAME}"
                )
                DcLog.i("[RFCOMM] waiting for an incoming connection")
                while (isActive && _isAdvertising.value) {
                    val incoming = try {
                        listener.accept()
                    } catch (io: IOException) {
                        if (_isAdvertising.value) {
                            DcLog.e("RFCOMM accept failed", io)
                        }
                        null
                    } ?: break

                    if (socket != null) {
                        DcLog.i("already connected, closing extra incoming socket")
                        incoming.closeQuietly()
                        continue
                    }
                    attachSocket(incoming)
                }
            } catch (security: SecurityException) {
                _linkEvents.tryEmit(LinkEvent.LinkFailed(DirectConnectError.PermissionDenied))
            } catch (error: Exception) {
                DcLog.e("RFCOMM listener failed", error)
                _linkEvents.tryEmit(
                    LinkEvent.LinkFailed(DirectConnectError.Unknown(error.message ?: "Listener failed", error))
                )
            } finally {
                _isAdvertising.value = false
                closeServerSocket()
            }
        }
    }

    override fun stopAdvertising() {
        _isAdvertising.value = false
        closeServerSocket()
        listenJob?.cancel()
        listenJob = null
        DcLog.i("RFCOMM listener stopped")
    }

    @SuppressLint("MissingPermission")
    override suspend fun connect(peer: Peer) {
        val error = verifyReady()
        if (error != null) {
            throw IllegalStateException(error.message)
        }
        if (socket != null) {
            throw IOException(ALREADY_CONNECTED)
        }
        stopDiscovery()
        val address = peer.transportAddress ?: throw IOException(PEER_NOT_FOUND)
        val device = devicesByAddress[address] ?: throw IOException(PEER_NOT_FOUND)
        DcLog.i("[RFCOMM] device selected address=$address name=${deviceNameOrNull(device)} bondState=${bondStateLabel(device)}")
        withContext(Dispatchers.IO) {
            val serviceUuid = BluetoothConstants.DIRECTCONNECT_SERVICE_UUID
            DcLog.i("[RFCOMM] createRfcommSocketToServiceRecord uuid=$serviceUuid service=${BluetoothConstants.SERVICE_NAME}")
            val remoteSocket = device.createRfcommSocketToServiceRecord(serviceUuid)
            try {
                DcLog.i("[RFCOMM] calling socket.connect() to $address timeout=${CONNECT_TIMEOUT_MS}ms")
                withTimeout(CONNECT_TIMEOUT_MS) {
                    remoteSocket.connect()
                }
                DcLog.i("[RFCOMM] socket.connect() SUCCESS to $address")
            } catch (_: TimeoutCancellationException) {
                DcLog.e("[RFCOMM] socket.connect() TIMED OUT after ${CONNECT_TIMEOUT_MS}ms to $address")
                remoteSocket.closeQuietly()
                throw IOException(CONNECTION_TIMED_OUT)
            } catch (failure: Exception) {
                DcLog.e("[RFCOMM] socket.connect() FAILED to $address: ${describe(failure)}", failure)
                remoteSocket.closeQuietly()
                throw failure
            }
            attachSocket(remoteSocket)
        }
    }

    override suspend fun disconnect() {
        closeLink(closedByLocalUser = true)
    }

    override suspend fun send(bytes: ByteArray) {
        withContext(Dispatchers.IO) {
            synchronized(linkLock) {
                val output = outputStream ?: throw IOException("Not connected")
                output.write(bytes)
                output.flush()
            }
        }
    }

    override fun close() {
        stopAdvertising()
        stopDiscovery()
        closeLink(closedByLocalUser = true)
        scope.cancel()
    }

    @SuppressLint("MissingPermission")
    private fun attachSocket(incoming: BluetoothSocket) {
        val device: BluetoothDevice? = incoming.remoteDevice
        val address = device?.address?.uppercase()
        if (device != null && address != null) {
            devicesByAddress[address] = device
        }
        synchronized(linkLock) {
            socket = incoming
            inputStream = incoming.inputStream
            outputStream = incoming.outputStream
        }
        closedByUs = false
        DcLog.i("transport connected")
        _linkEvents.tryEmit(LinkEvent.LinkReady(address))
        startReadLoop()
    }

    private fun startReadLoop() {
        readJob?.cancel()
        val input = inputStream ?: return
        readJob = scope.launch {
            val reader = PacketStreamReader(input)
            try {
                while (isActive) {
                    val packet = reader.readPacket() ?: break
                    DcLog.i("packet received ${packet.messageType} id=${packet.messageId}")
                    _incomingPackets.emit(packet)
                }
                if (!closedByUs) {
                    _linkEvents.tryEmit(LinkEvent.LinkClosed)
                }
            } catch (mismatch: ProtocolVersionMismatchException) {
                sendErrorPacketQuietly()
                _linkEvents.tryEmit(LinkEvent.LinkFailed(DirectConnectError.ProtocolVersionMismatch))
            } catch (malformed: MalformedPacketException) {
                DcLog.e("malformed packet", malformed)
                _linkEvents.tryEmit(
                    LinkEvent.LinkFailed(DirectConnectError.Unknown(malformed.message ?: "Malformed packet"))
                )
            } catch (io: IOException) {
                if (!closedByUs) {
                    DcLog.e("RFCOMM read failed", io)
                    _linkEvents.tryEmit(LinkEvent.LinkClosed)
                }
            } finally {
                closeLink(closedByLocalUser = closedByUs)
            }
        }
    }

    private fun sendErrorPacketQuietly() {
        try {
            val packet = Packet(
                protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
                messageType = MessageType.ERROR,
                messageId = 0L,
                payload = HandshakeCodec.encodeError("PROTOCOL_VERSION_MISMATCH")
            )
            val bytes = PacketEncoder.encode(packet)
            synchronized(linkLock) {
                val output = outputStream ?: return
                output.write(bytes)
                output.flush()
            }
        } catch (_: Exception) {
            // Best-effort; the stream may already be dead.
        }
    }

    private fun closeLink(closedByLocalUser: Boolean) {
        closedByUs = closedByLocalUser
        readJob?.cancel()
        readJob = null
        synchronized(linkLock) {
            inputStream.closeQuietly()
            outputStream.closeQuietly()
            socket.closeQuietly()
            inputStream = null
            outputStream = null
            socket = null
        }
    }

    private fun closeServerSocket() {
        try {
            serverSocket?.close()
        } catch (_: IOException) {
        }
        serverSocket = null
    }

    private fun requireAdapter(): BluetoothAdapter {
        return BluetoothSupport.adapter(appContext)
            ?: throw IllegalStateException("Bluetooth hardware not found")
    }

    /**
     * A discovered device has no logical DirectConnect id yet, so the Bluetooth address
     * is used for both until DEVICE_INFO arrives during the handshake.
     */
    @SuppressLint("MissingPermission")
    private fun toPeer(device: BluetoothDevice): Peer {
        val address = device.address?.uppercase() ?: "UNKNOWN"
        val name = deviceNameOrNull(device)
        return Peer(
            id = address,
            displayName = name?.ifBlank { null } ?: address,
            platform = PeerPlatform.UNKNOWN,
            availableTransports = setOf(TransportType.BLUETOOTH),
            capabilities = setOf(Capability.MESSAGE, Capability.ACK_RETRY),
            transportAddress = address
        )
    }

    @SuppressLint("MissingPermission")
    private fun deviceNameOrNull(device: BluetoothDevice): String? = try {
        device.name
    } catch (_: SecurityException) {
        null
    }

    @SuppressLint("MissingPermission")
    private fun bondStateLabel(device: BluetoothDevice): String = try {
        when (device.bondState) {
            BluetoothDevice.BOND_BONDED -> "BONDED"
            BluetoothDevice.BOND_BONDING -> "BONDING"
            BluetoothDevice.BOND_NONE -> "NONE"
            else -> "UNKNOWN"
        }
    } catch (_: SecurityException) {
        "UNREADABLE"
    }

    /** Exception type, message and the whole cause chain, for connection diagnostics. */
    private fun describe(error: Throwable): String {
        val parts = mutableListOf<String>()
        var current: Throwable? = error
        while (current != null) {
            parts += "${current::class.java.name}: ${current.message}"
            current = current.cause.takeIf { it !== current }
        }
        return parts.joinToString(" <- ")
    }

    private fun parcelDevice(intent: Intent): BluetoothDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
    }

    // The two-argument overload is only reached below API 33, where the flag does not exist.
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerDiscoveryReceiver(receiver: BroadcastReceiver, filter: IntentFilter) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            appContext.registerReceiver(receiver, filter)
        }
    }

    private fun unregisterDiscoveryReceiver() {
        val receiver = discoveryReceiver ?: return
        discoveryReceiver = null
        try {
            appContext.unregisterReceiver(receiver)
        } catch (_: IllegalArgumentException) {
            // Already unregistered.
        }
    }

    private fun BluetoothSocket?.closeQuietly() {
        try {
            this?.close()
        } catch (_: IOException) {
        }
    }

    private fun InputStream?.closeQuietly() {
        try {
            this?.close()
        } catch (_: IOException) {
        }
    }

    private fun OutputStream?.closeQuietly() {
        try {
            this?.close()
        } catch (_: IOException) {
        }
    }

    companion object {
        const val PEER_NOT_FOUND = "PEER_NOT_FOUND"
        const val ALREADY_CONNECTED = "ALREADY_CONNECTED"
        const val CONNECTION_TIMED_OUT = "CONNECTION_TIMED_OUT"
        private const val CONNECT_TIMEOUT_MS = 15_000L
    }
}
