package com.directconnect.sdk.core

import com.directconnect.sdk.error.DirectConnectError
import com.directconnect.sdk.model.Capability
import com.directconnect.sdk.model.DirectConnectEvent
import com.directconnect.sdk.model.Peer
import com.directconnect.sdk.model.PeerPlatform
import com.directconnect.sdk.model.TransportType
import com.directconnect.sdk.protocol.MessageType
import com.directconnect.sdk.transfer.LocalFileSource
import com.directconnect.sdk.transfer.OutgoingFileTransfer
import com.directconnect.sdk.testing.FakeTransport
import com.directconnect.sdk.testing.awaitUntil
import com.directconnect.sdk.testing.recordEvents
import com.directconnect.sdk.testing.unusedContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * End-to-end file transfer between two clients over [FakeTransport], with a real secure
 * session so every FILE_* packet is genuinely encrypted.
 */
class FileTransferFlowTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val addressA = "AA:AA:AA:AA:AA:AA"
    private val addressB = "BB:BB:BB:BB:BB:BB"
    private val localPeerA = localPeer("android-a", "Phone A")
    private val localPeerB = localPeer("android-b", "Phone B")

    private lateinit var transportA: FakeTransport
    private lateinit var transportB: FakeTransport
    private lateinit var clientA: DirectConnectClient
    private lateinit var clientB: DirectConnectClient
    private lateinit var eventsA: List<DirectConnectEvent>
    private lateinit var eventsB: List<DirectConnectEvent>
    private lateinit var incomingDirectory: File
    private val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Before
    fun setUp() {
        incomingDirectory = temporaryFolder.newFolder("incoming")
        transportA = FakeTransport(addressA)
        transportB = FakeTransport(addressB)
        transportA.pairWith(transportB)

        clientA = client(localPeerA, transportA, temporaryFolder.newFolder("incoming-a"))
        clientB = client(localPeerB, transportB, incomingDirectory)
        eventsA = recordEvents(clientA, testScope)
        eventsB = recordEvents(clientB, testScope)
    }

    @After
    fun tearDown() {
        clientA.close()
        clientB.close()
        testScope.cancel()
    }

    @Test
    fun sendFile_withoutASecureSession_isRefused() {
        clientA.sendFile(LocalFileSource(fileOf("early.txt", 10)))

        awaitUntil("A refuses the transfer") {
            errorsOn(eventsA).contains(DirectConnectError.SecureSessionRequired)
        }
        assertTrue(transfersStartedOn(eventsA).isEmpty())
    }

    @Test
    fun smallFile_arrivesVerifiedAndSaved() {
        connect()
        val source = fileOf("notes.txt", 12)

        clientA.sendFile(LocalFileSource(source))

        awaitUntil("A reports the transfer completed") { completionsOn(eventsA).isNotEmpty() }
        awaitUntil("B reports the file saved") { completionsOn(eventsB).isNotEmpty() }

        val saved = File(completionsOn(eventsB).single().savedPath!!)
        assertArrayEquals(source.readBytes(), saved.readBytes())
        assertEquals("notes.txt", saved.name)
        assertEquals(OutgoingFileTransfer.State.Completed, clientA.outgoingTransferState() ?: OutgoingFileTransfer.State.Completed)
    }

    @Test
    fun emptyFile_isTransferred() {
        connect()
        val source = fileOf("empty.bin", 0)

        clientA.sendFile(LocalFileSource(source))

        awaitUntil("A completes") { completionsOn(eventsA).isNotEmpty() }
        assertEquals(0L, File(completionsOn(eventsB).single().savedPath!!).length())
    }

    @Test
    fun multiChunkFile_arrivesIntact() {
        connect()
        val source = fileOf("photo.jpg", 64 * 1024 * 3 + 777)

        clientA.sendFile(LocalFileSource(source))

        awaitUntil("A completes", timeoutMs = 20_000) { completionsOn(eventsA).isNotEmpty() }
        val saved = File(completionsOn(eventsB).single().savedPath!!)
        assertArrayEquals(source.readBytes(), saved.readBytes())

        val progress = progressOn(eventsA)
        assertTrue("progress is reported per chunk", progress.size >= 4)
        assertEquals(source.length(), progress.last().bytesTransferred)
        assertEquals(100, progress.last().percentage)
    }

    /** The wire must never carry the file name or its bytes in the clear. */
    @Test
    fun fileTrafficIsEncrypted() {
        connect()
        val source = fileOf("secret-name.txt", 40)
        source.writeText("PLAINTEXT-MARKER-0123456789ABCDEFGHIJKLMN")

        clientA.sendFile(LocalFileSource(source))
        awaitUntil("A completes") { completionsOn(eventsA).isNotEmpty() }

        val start = transportA.sentPackets().single { it.messageType == MessageType.FILE_START }
        val chunk = transportA.sentPackets().first { it.messageType == MessageType.FILE_CHUNK }
        assertFalse(String(start.payload, StandardCharsets.UTF_8).contains("secret-name"))
        assertFalse(String(chunk.payload, StandardCharsets.UTF_8).contains("PLAINTEXT-MARKER"))
    }

    /**
     * The whole point of this phase: every chunk being acknowledged is not the same as the
     * file having arrived. The sender waits for FILE_RECEIVED before reporting completion.
     */
    @Test
    fun allChunksAcknowledgedIsNotYetCompleted() {
        connect()
        transportB.holdFileResults(true)
        val source = fileOf("held.txt", 100)

        clientA.sendFile(LocalFileSource(source))

        awaitUntil("A has sent FILE_END") {
            transportA.sentPackets().any { it.messageType == MessageType.FILE_END }
        }
        awaitUntil("every chunk has been acknowledged") { clientA.pendingAckCount() == 0 }
        Thread.sleep(300)

        assertEquals(
            OutgoingFileTransfer.State.WaitingForReceiverConfirmation,
            clientA.outgoingTransferState()
        )
        assertTrue("no completion before FILE_RECEIVED", completionsOn(eventsA).isEmpty())

        runBlocking { transportB.releaseFileResults() }
        awaitUntil("FILE_RECEIVED completes the transfer") { completionsOn(eventsA).isNotEmpty() }
    }

    @Test
    fun fileReceivedMovesTheSenderToCompleted() {
        connect()
        clientA.sendFile(LocalFileSource(fileOf("ok.txt", 50)))

        awaitUntil("B sends FILE_RECEIVED") {
            transportB.sentPackets().any { it.messageType == MessageType.FILE_RECEIVED }
        }
        awaitUntil("A completes") { completionsOn(eventsA).isNotEmpty() }
    }

    @Test
    fun secondConcurrentSendIsRefused() {
        connect()
        transportB.holdFileResults(true)
        clientA.sendFile(LocalFileSource(fileOf("first.txt", 100)))
        awaitUntil("the first transfer is waiting") {
            clientA.outgoingTransferState() == OutgoingFileTransfer.State.WaitingForReceiverConfirmation
        }

        clientA.sendFile(LocalFileSource(fileOf("second.txt", 100)))
        awaitUntil("the second send is refused") {
            errorsOn(eventsA).contains(DirectConnectError.TransferAlreadyInProgress)
        }
        runBlocking { transportB.releaseFileResults() }
    }

    /**
     * The receiver cannot create the file, answers FILE_FAILED, and the sender must end in
     * Failed rather than Completed even though every chunk was acknowledged.
     */
    @Test
    fun fileFailedFromTheReceiverMovesTheSenderToFailed() {
        val blockedDirectory = File(temporaryFolder.root, "not-a-directory")
        blockedDirectory.writeText("this is a file, so no file can be created inside it")

        val senderTransport = FakeTransport("CC:CC:CC:CC:CC:CC")
        val receiverTransport = FakeTransport("DD:DD:DD:DD:DD:DD")
        senderTransport.pairWith(receiverTransport)
        val sender = client(localPeerA, senderTransport, temporaryFolder.newFolder("sender-in"))
        val receiver = client(localPeerB, receiverTransport, blockedDirectory)
        val senderEvents = recordEvents(sender, testScope)
        val receiverEvents = recordEvents(receiver, testScope)

        try {
            sender.connect(peerFor(localPeerB, "DD:DD:DD:DD:DD:DD"), TransportType.BLUETOOTH)
            awaitUntil("the receiver is asked to approve") {
                receiver.connectionState.value is ConnectionState.AwaitingApproval
            }
            receiver.acceptConnection(
                (receiver.connectionState.value as ConnectionState.AwaitingApproval).peer
            )
            awaitUntil("both sides show a verification code") {
                senderEvents.any { it is DirectConnectEvent.SecurityVerificationRequired } &&
                    receiverEvents.any { it is DirectConnectEvent.SecurityVerificationRequired }
            }
            sender.confirmSecurity()
            receiver.confirmSecurity()
            awaitUntil("the secure session is up") {
                sender.connectionState.value is ConnectionState.Connected
            }

            sender.sendFile(LocalFileSource(fileOf("doomed.txt", 40)))

            awaitUntil("the receiver reports FILE_FAILED") {
                receiverTransport.sentPackets().any { it.messageType == MessageType.FILE_FAILED }
            }
            awaitUntil("the sender ends in Failed") { failuresOn(senderEvents).isNotEmpty() }
            assertTrue(completionsOn(senderEvents).isEmpty())
            assertTrue(
                failuresOn(senderEvents).last().error is DirectConnectError.TransferRejectedByPeer
            )
        } finally {
            sender.close()
            receiver.close()
        }
    }

    @Test
    fun finalConfirmationTimeoutFailsTheTransfer() {
        connect()
        transportB.holdFileResults(true)

        clientA.sendFile(LocalFileSource(fileOf("slow.txt", 100)))

        awaitUntil("A gives up waiting for confirmation", timeoutMs = 10_000) {
            failuresOn(eventsA).any { it.error == DirectConnectError.FinalConfirmationTimeout }
        }
        assertTrue(completionsOn(eventsA).isEmpty())
    }

    /** A lost chunk ACK must resend the identical encrypted packet and not write twice. */
    @Test
    fun lostChunkAckResendsIdenticalBytesAndWritesOnce() {
        connect()
        val source = fileOf("retry.bin", 64 * 1024 + 100)
        transportB.dropNextAcks(1)

        clientA.sendFile(LocalFileSource(source))

        awaitUntil("A completes", timeoutMs = 20_000) { completionsOn(eventsA).isNotEmpty() }

        val chunks = transportA.sentPackets().filter { it.messageType == MessageType.FILE_CHUNK }
        val firstChunkSends = chunks.filter { it.messageId == chunks.first().messageId }
        assertTrue("the chunk must have been retransmitted", firstChunkSends.size >= 2)
        for (retransmission in firstChunkSends.drop(1)) {
            assertArrayEquals(firstChunkSends[0].payload, retransmission.payload)
        }

        val saved = File(completionsOn(eventsB).single().savedPath!!)
        assertArrayEquals(source.readBytes(), saved.readBytes())
    }

    @Test
    fun disconnectDuringTransferFailsItAndLeavesNoPartialFile() {
        connect()
        // Only the first chunk gets through, so the transfer is genuinely in flight.
        transportA.forwardOnlyFirstFileChunks(1)
        clientA.sendFile(LocalFileSource(fileOf("interrupted.bin", 64 * 1024 * 3)))
        awaitUntil("B has written the first chunk") { progressOn(eventsB).isNotEmpty() }

        runBlocking { transportA.simulateRemoteDrop() }

        awaitUntil("A fails the transfer") { failuresOn(eventsA).isNotEmpty() }
        awaitUntil("B fails the transfer") { failuresOn(eventsB).isNotEmpty() }
        assertEquals(DirectConnectError.ConnectionLost, failuresOn(eventsA).last().error)

        val leftovers = incomingDirectory.listFiles()?.filter { it.length() > 0 } ?: emptyList()
        assertTrue("no partial file may remain: $leftovers", leftovers.isEmpty())
    }

    @Test
    fun aSecondTransferCanRunAfterTheFirstOneFinished() {
        connect()
        clientA.sendFile(LocalFileSource(fileOf("one.txt", 30)))
        awaitUntil("the first transfer completes") { completionsOn(eventsA).size == 1 }

        clientA.sendFile(LocalFileSource(fileOf("two.txt", 30)))
        awaitUntil("the second transfer completes") { completionsOn(eventsA).size == 2 }

        assertEquals(2, completionsOn(eventsB).size)
        assertNotNull(completionsOn(eventsB)[1].savedPath)
    }

    private fun connect() {
        clientA.connect(peerFor(localPeerB, addressB), TransportType.BLUETOOTH)
        awaitUntil("B is asked to approve") { clientB.connectionState.value is ConnectionState.AwaitingApproval }
        clientB.acceptConnection((clientB.connectionState.value as ConnectionState.AwaitingApproval).peer)
        awaitUntil("both sides show a verification code") {
            eventsA.any { it is DirectConnectEvent.SecurityVerificationRequired } &&
                eventsB.any { it is DirectConnectEvent.SecurityVerificationRequired }
        }
        clientA.confirmSecurity()
        clientB.confirmSecurity()
        awaitUntil("the secure session is up") {
            clientA.connectionState.value is ConnectionState.Connected &&
                clientB.connectionState.value is ConnectionState.Connected
        }
    }

    private fun client(peer: Peer, transport: FakeTransport, directory: File) = DirectConnectClient(
        context = unusedContext(),
        localPeer = peer,
        ackTimeoutMs = 200,
        maxRetries = 3,
        transport = transport,
        finalConfirmationTimeoutMs = 3_000,
        incomingFileDirectory = directory
    )

    private fun fileOf(name: String, size: Int): File {
        val file = File(temporaryFolder.newFolder(), name)
        file.parentFile?.mkdirs()
        file.writeBytes(ByteArray(size) { (it % 251).toByte() })
        return file
    }

    private fun transfersStartedOn(events: List<DirectConnectEvent>) =
        snapshot(events).filterIsInstance<DirectConnectEvent.TransferStarted>()

    private fun progressOn(events: List<DirectConnectEvent>) =
        snapshot(events).filterIsInstance<DirectConnectEvent.TransferProgress>()

    private fun completionsOn(events: List<DirectConnectEvent>) =
        snapshot(events).filterIsInstance<DirectConnectEvent.TransferCompleted>()

    private fun failuresOn(events: List<DirectConnectEvent>) =
        snapshot(events).filterIsInstance<DirectConnectEvent.TransferFailed>()

    private fun errorsOn(events: List<DirectConnectEvent>) =
        snapshot(events).filterIsInstance<DirectConnectEvent.Error>().map { it.error }

    private fun snapshot(events: List<DirectConnectEvent>) = synchronized(events) { events.toList() }

    private fun localPeer(id: String, name: String) = Peer(
        id = id,
        displayName = name,
        platform = PeerPlatform.ANDROID,
        availableTransports = setOf(TransportType.BLUETOOTH),
        capabilities = setOf(Capability.MESSAGE, Capability.ACK_RETRY)
    )

    private fun peerFor(remote: Peer, address: String) = Peer(
        id = address,
        displayName = remote.displayName,
        platform = PeerPlatform.UNKNOWN,
        availableTransports = setOf(TransportType.BLUETOOTH),
        capabilities = emptySet(),
        transportAddress = address
    )
}
