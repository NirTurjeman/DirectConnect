package com.directconnect.demo

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.directconnect.sdk.core.ConnectionState
import com.directconnect.sdk.core.DirectConnectClient
import com.directconnect.sdk.model.DirectConnectEvent
import com.directconnect.sdk.model.Peer
import com.directconnect.sdk.model.TransportType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : Activity() {

    private lateinit var client: DirectConnectClient
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val chatLog = StringBuilder()
    private var incomingDialog: AlertDialog? = null
    private var securityDialog: AlertDialog? = null
    private var discoverableStatus = DiscoverableStatus.NO

    private lateinit var myDeviceText: TextView
    private lateinit var bluetoothStatusText: TextView
    private lateinit var listenerStatusText: TextView
    private lateinit var discoverableStatusText: TextView
    private lateinit var connectionStatusText: TextView
    private lateinit var setupSection: LinearLayout
    private lateinit var chatSection: LinearLayout
    private lateinit var peersContainer: LinearLayout
    private lateinit var connectedToText: TextView
    private lateinit var messagesText: TextView
    private lateinit var messageInput: EditText
    private lateinit var advertiseButton: Button
    private lateinit var transferStatusText: TextView
    private lateinit var transferProgressBar: ProgressBar

    private val scanModeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_SCAN_MODE_CHANGED) return
            val mode = intent.getIntExtra(
                BluetoothAdapter.EXTRA_SCAN_MODE,
                BluetoothAdapter.SCAN_MODE_NONE
            )
            discoverableStatus = when (mode) {
                BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE -> DiscoverableStatus.YES
                else -> if (discoverableStatus == DiscoverableStatus.YES) {
                    DiscoverableStatus.EXPIRED
                } else {
                    discoverableStatus
                }
            }
            refreshStatus()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        client = DirectConnectClient(applicationContext)
        bindViews()
        bindButtons()
        collectSdk()
        registerScanModeReceiver()
        refreshStatus()
        requestBluetoothPermissionsIfNeeded()
    }

    override fun onDestroy() {
        incomingDialog?.dismiss()
        securityDialog?.dismiss()
        unregisterScanModeReceiver()
        uiScope.cancel()
        client.close()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        if (requestCode == REQUEST_BT_PERMISSIONS) {
            if (grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                toast("Bluetooth permissions granted")
            } else {
                toast("Nearby Devices permission is required")
            }
            refreshStatus()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQUEST_PICK_FILE) {
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null) {
                client.sendFile(uri)
            }
            return
        }
        if (requestCode != REQUEST_DISCOVERABLE) return
        if (resultCode == RESULT_CANCELED) {
            discoverableStatus = DiscoverableStatus.DENIED
            toast("Discoverable mode declined. Bonded/known peers can still connect.")
        } else {
            discoverableStatus = DiscoverableStatus.YES
        }
        refreshStatus()
    }

    private fun bindViews() {
        myDeviceText = findViewById(R.id.myDeviceText)
        bluetoothStatusText = findViewById(R.id.bluetoothStatusText)
        listenerStatusText = findViewById(R.id.listenerStatusText)
        discoverableStatusText = findViewById(R.id.discoverableStatusText)
        connectionStatusText = findViewById(R.id.connectionStatusText)
        setupSection = findViewById(R.id.setupSection)
        chatSection = findViewById(R.id.chatSection)
        peersContainer = findViewById(R.id.peersContainer)
        connectedToText = findViewById(R.id.connectedToText)
        messagesText = findViewById(R.id.messagesText)
        messageInput = findViewById(R.id.messageInput)
        advertiseButton = findViewById(R.id.advertiseButton)
        transferStatusText = findViewById(R.id.transferStatusText)
        transferProgressBar = findViewById(R.id.transferProgressBar)
    }

    private fun bindButtons() {
        advertiseButton.setOnClickListener { startAdvertisingClicked() }
        findViewById<Button>(R.id.stopAdvertiseButton).setOnClickListener {
            client.stopAdvertising()
            refreshStatus()
        }
        findViewById<Button>(R.id.scanButton).setOnClickListener {
            if (!ensureReady()) return@setOnClickListener
            client.startDiscovery()
        }
        findViewById<Button>(R.id.stopScanButton).setOnClickListener {
            client.stopDiscovery()
        }
        findViewById<Button>(R.id.sendButton).setOnClickListener {
            val text = messageInput.text.toString().trim()
            if (text.isEmpty()) return@setOnClickListener
            client.sendMessage(text)
            appendChat("Me: $text")
            messageInput.setText("")
        }
        findViewById<Button>(R.id.sendFileButton).setOnClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
            startActivityForResult(intent, REQUEST_PICK_FILE)
        }
        findViewById<Button>(R.id.disconnectButton).setOnClickListener {
            client.disconnect()
        }
    }

    private fun collectSdk() {
        uiScope.launch {
            client.connectionState.collect { state ->
                connectionStatusText.text = "State: ${stateLabel(state)}"
                val connected = state is ConnectionState.Connected
                setupSection.visibility = if (connected) View.GONE else View.VISIBLE
                chatSection.visibility = if (connected) View.VISIBLE else View.GONE
                if (connected) {
                    connectedToText.text =
                        "Connected to ${state.peer.displayName}\nBluetooth, end-to-end encrypted"
                }
                if (state is ConnectionState.Disconnected || state is ConnectionState.Error) {
                    dismissDialogs()
                }
                refreshStatus()
            }
        }
        uiScope.launch {
            client.discoveredPeers.collect { peers -> renderPeers(peers) }
        }
        uiScope.launch {
            client.events.collect { event -> handleEvent(event) }
        }
        uiScope.launch {
            client.isAdvertising.collect { advertising ->
                advertiseButton.text = if (advertising) "Advertising…" else "Start Advertising"
                refreshStatus()
            }
        }
    }

    private fun startAdvertisingClicked() {
        if (!ensureReady()) return
        client.startAdvertising()
        discoverableStatus = DiscoverableStatus.REQUESTED
        refreshStatus()
        requestDiscoverabilityIfNeeded()
    }

    @SuppressLint("MissingPermission")
    private fun requestDiscoverabilityIfNeeded() {
        val adapter = bluetoothAdapter()
        try {
            if (adapter?.scanMode == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE) {
                discoverableStatus = DiscoverableStatus.YES
                refreshStatus()
                return
            }
        } catch (_: SecurityException) {
            // Still ask the user through the system dialog.
        }

        val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
        intent.putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, DISCOVERABLE_SECONDS)
        startActivityForResult(intent, REQUEST_DISCOVERABLE)
    }

    private fun handleEvent(event: DirectConnectEvent) {
        when (event) {
            is DirectConnectEvent.ConnectionRequested -> showIncomingRequest(event.peer)
            is DirectConnectEvent.SecurityVerificationRequired -> showSecurityCode(event.verificationCode)
            is DirectConnectEvent.Connected -> {
                dismissDialogs()
                toast("Secure connection to ${event.session.remotePeer.displayName}")
            }
            is DirectConnectEvent.Disconnected -> {
                dismissDialogs()
                toast(event.reason ?: "Disconnected")
            }
            is DirectConnectEvent.TransferStarted -> {
                val direction = if (event.outgoing) "Sending" else "Receiving"
                transferProgressBar.visibility = View.VISIBLE
                transferProgressBar.progress = 0
                showTransferStatus("$direction ${event.fileName} (${formatSize(event.totalBytes)})")
            }
            is DirectConnectEvent.TransferProgress -> {
                transferProgressBar.progress = event.percentage
                showTransferStatus("${event.fileName}  ${event.percentage}%")
            }
            is DirectConnectEvent.TransferCompleted -> {
                transferProgressBar.progress = 100
                val where = event.savedPath?.let { "\nSaved to $it" } ?: ""
                showTransferStatus("Transfer completed, SHA-256 verified: ${event.fileName}$where")
                appendChat("File transferred: ${event.fileName}")
            }
            is DirectConnectEvent.TransferFailed -> {
                transferProgressBar.visibility = View.GONE
                showTransferStatus("Transfer failed: ${event.fileName} (${event.error.message})")
            }
            is DirectConnectEvent.MessageReceived -> {
                val name = event.from?.displayName ?: "Peer"
                appendChat("$name: ${event.message}")
            }
            is DirectConnectEvent.Error -> toast(event.error.message)
            else -> Unit
        }
    }

    private fun showIncomingRequest(peer: Peer) {
        incomingDialog?.dismiss()
        incomingDialog = AlertDialog.Builder(this)
            .setMessage("${peer.displayName} wants to connect")
            .setNegativeButton("Reject") { _, _ -> client.rejectConnection(peer) }
            .setPositiveButton("Accept") { _, _ -> client.acceptConnection(peer) }
            .setCancelable(false)
            .show()
    }

    private fun showTransferStatus(text: String) {
        transferStatusText.text = text
    }

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
        bytes >= 1024 -> "%.1f KB".format(bytes / 1024.0)
        else -> "$bytes B"
    }

    private fun showSecurityCode(code: String) {
        securityDialog?.dismiss()
        securityDialog = AlertDialog.Builder(this)
            .setTitle("Secure connection")
            .setMessage("Code: $code\n\nConfirm that this code matches the other device.")
            .setNegativeButton("Cancel") { _, _ -> client.rejectSecurity() }
            .setPositiveButton("Confirm") { _, _ -> client.confirmSecurity() }
            .setCancelable(false)
            .show()
    }

    private fun dismissDialogs() {
        incomingDialog?.dismiss()
        securityDialog?.dismiss()
    }

    private fun renderPeers(peers: List<Peer>) {
        peersContainer.removeAllViews()
        if (peers.isEmpty()) {
            val empty = TextView(this)
            empty.text = "No devices yet. Scan while the other phone is advertising."
            peersContainer.addView(empty)
            return
        }
        for (peer in peers) {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.VERTICAL
            row.setPadding(0, 12, 0, 12)

            val label = TextView(this)
            label.text = "${peer.displayName}\nBluetooth ${peer.transportAddress}"
            label.textSize = 16f

            val connect = Button(this)
            connect.text = "Connect"
            connect.setOnClickListener {
                if (!ensureReady()) return@setOnClickListener
                client.connect(peer, TransportType.BLUETOOTH)
            }

            row.addView(label)
            row.addView(connect)
            peersContainer.addView(row)
        }
    }

    private fun appendChat(line: String) {
        if (chatLog.isNotEmpty()) chatLog.append('\n')
        chatLog.append(line)
        messagesText.text = chatLog.toString()
    }

    private fun refreshStatus() {
        myDeviceText.text = "My Device:\n${client.localPeer.displayName}"
        val bluetooth = when {
            !client.hasBluetoothPermissions() -> "Permission needed"
            client.isBluetoothEnabled() -> "Enabled"
            else -> "Disabled"
        }
        bluetoothStatusText.text = "Bluetooth: $bluetooth"

        val listener = if (client.isAdvertising.value) "Active" else "Off"
        listenerStatusText.text = "Bluetooth Listener: $listener"

        discoverableStatusText.text = "Discoverable: ${discoverableLabel()}"
    }

    private fun discoverableLabel(): String = when (discoverableStatus) {
        DiscoverableStatus.NO -> "no"
        DiscoverableStatus.REQUESTED -> "requested"
        DiscoverableStatus.YES -> "yes (${DISCOVERABLE_SECONDS}s)"
        DiscoverableStatus.DENIED -> "denied — bonded/known peers only"
        DiscoverableStatus.EXPIRED -> "expired — bonded/known peers only"
    }

    private fun bluetoothAdapter(): BluetoothAdapter? {
        val manager = getSystemService(BluetoothManager::class.java)
        return manager?.adapter
    }

    private fun registerScanModeReceiver() {
        val filter = IntentFilter(BluetoothAdapter.ACTION_SCAN_MODE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(scanModeReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(scanModeReceiver, filter)
        }
    }

    private fun unregisterScanModeReceiver() {
        try {
            unregisterReceiver(scanModeReceiver)
        } catch (_: IllegalArgumentException) {
            // Already unregistered.
        }
    }

    private fun ensureReady(): Boolean {
        if (!client.hasBluetoothPermissions()) {
            requestBluetoothPermissionsIfNeeded()
            toast("Grant Nearby Devices permission")
            return false
        }
        if (!client.isBluetoothEnabled()) {
            toast("Enable Bluetooth first")
            return false
        }
        return true
    }

    private fun requestBluetoothPermissionsIfNeeded() {
        val missing = client.requiredBluetoothPermissions().filter { permission ->
            checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQUEST_BT_PERMISSIONS)
        }
    }

    private fun stateLabel(state: ConnectionState): String = when (state) {
        ConnectionState.Idle -> "Idle"
        ConnectionState.Discovering -> "Discovering"
        is ConnectionState.ConnectingTransport -> "Connecting transport"
        is ConnectionState.AwaitingApproval -> "Awaiting approval"
        is ConnectionState.Handshaking -> "Handshaking"
        is ConnectionState.SecuringSession -> "Securing session"
        is ConnectionState.Connected -> "Secure Connected"
        is ConnectionState.Disconnected -> "Disconnected"
        is ConnectionState.Error -> "Error: ${state.error.message}"
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val REQUEST_BT_PERMISSIONS = 1001
        private const val REQUEST_DISCOVERABLE = 1002
        private const val REQUEST_PICK_FILE = 1003
        private const val DISCOVERABLE_SECONDS = 120
    }

    private enum class DiscoverableStatus {
        NO,
        REQUESTED,
        YES,
        DENIED,
        EXPIRED
    }
}
