package com.directconnect.sdk.core

import com.directconnect.sdk.error.DirectConnectError
import com.directconnect.sdk.model.Capability
import com.directconnect.sdk.model.DirectConnectEvent
import com.directconnect.sdk.model.Peer
import com.directconnect.sdk.model.PeerPlatform
import com.directconnect.sdk.model.TransportType
import com.directconnect.sdk.protocol.MessageType
import com.directconnect.sdk.security.SecureChannel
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.charset.StandardCharsets

/**
 * Two DirectConnectClients wired together through [FakeTransport], covering the flows
 * that only appear when both sides talk to each other.
 */
class SessionFlowTest {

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
    private val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Before
    fun setUp() {
        transportA = FakeTransport(addressA)
        transportB = FakeTransport(addressB)
        transportA.pairWith(transportB)

        clientA = DirectConnectClient(
            context = unusedContext(),
            localPeer = localPeerA,
            ackTimeoutMs = 200,
            maxRetries = 3,
            transport = transportA
        )
        clientB = DirectConnectClient(
            context = unusedContext(),
            localPeer = localPeerB,
            ackTimeoutMs = 200,
            maxRetries = 3,
            transport = transportB
        )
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
    fun fullConnection_bothSidesReachConnected() {
        connectAToB()

        val connectedOnA = clientA.connectionState.value as ConnectionState.Connected
        val connectedOnB = clientB.connectionState.value as ConnectionState.Connected

        assertEquals(localPeerB.id, connectedOnA.peer.id)
        assertEquals(localPeerA.id, connectedOnB.peer.id)
    }

    /** The logical id arrives in DEVICE_INFO but the Bluetooth address must survive it. */
    @Test
    fun connectedPeer_keepsTransportAddressAfterDeviceInfo() {
        connectAToB()

        val connectedOnA = clientA.connectionState.value as ConnectionState.Connected
        assertEquals(localPeerB.id, connectedOnA.peer.id)
        assertEquals(addressB, connectedOnA.peer.transportAddress)
    }

    @Test
    fun message_isReceivedOnceAndAcknowledged() {
        connectAToB()

        clientA.sendMessage("hello")

        awaitUntil("B receives the message") { messagesOn(eventsB).isNotEmpty() }
        awaitUntil("A has no pending ACK") { clientA.pendingAckCount() == 0 }

        assertEquals(listOf("hello"), messagesOn(eventsB))
    }

    /** A lost ACK makes A retransmit the same messageId; B must not show it twice. */
    @Test
    fun lostAck_causesRetryButOnlyOneDelivery() {
        connectAToB()

        transportB.dropNextAcks(1)
        clientA.sendMessage("only once")

        awaitUntil("A is waiting for an ACK") { clientA.pendingAckCount() == 1 }
        awaitUntil("B receives the first copy") { messagesOn(eventsB).isNotEmpty() }
        awaitUntil("the retransmission is acknowledged") { clientA.pendingAckCount() == 0 }
        Thread.sleep(200)

        assertEquals(listOf("only once"), messagesOn(eventsB))
        assertTrue(
            "a retransmission must not tear the session down",
            clientA.connectionState.value is ConnectionState.Connected &&
                clientB.connectionState.value is ConnectionState.Connected
        )
    }

    @Test
    fun reject_endsSessionWithoutReportingALocalError() {
        clientA.connect(peerFor(localPeerB, addressB), TransportType.BLUETOOTH)
        awaitUntil("B is asked to approve") { clientB.connectionState.value is ConnectionState.AwaitingApproval }

        clientB.rejectConnection(pendingPeerOn(clientB))

        awaitUntil("B ends the session") { clientB.connectionState.value is ConnectionState.Disconnected }
        awaitUntil("A is told it was rejected") {
            (clientA.connectionState.value as? ConnectionState.Error)?.error == DirectConnectError.ConnectionRejected
        }
        assertTrue(errorsOn(eventsB).isEmpty())
    }

    /**
     * The connection-loss detection used to stop working after the first local disconnect,
     * because the "closed by us" flag was never cleared for the next session.
     */
    @Test
    fun connectionLoss_isStillDetectedAfterAnEarlierLocalDisconnect() {
        connectAToB()

        clientA.disconnect()
        awaitUntil("A is disconnected") { clientA.connectionState.value is ConnectionState.Disconnected }
        awaitUntil("B is disconnected") { clientB.connectionState.value is ConnectionState.Disconnected }

        clientB.connect(peerFor(localPeerA, addressA), TransportType.BLUETOOTH)
        awaitUntil("A is asked to approve") { clientA.connectionState.value is ConnectionState.AwaitingApproval }
        clientA.acceptConnection(pendingPeerOn(clientA))
        confirmSecurityOnBothSides(expectedCodeCount = 2)
        awaitUntil("the second session is connected") {
            clientA.connectionState.value is ConnectionState.Connected
        }

        runBlocking { transportA.simulateRemoteDrop() }

        awaitUntil("A reports the lost connection") {
            (clientA.connectionState.value as? ConnectionState.Error)?.error == DirectConnectError.ConnectionLost
        }
    }

    @Test
    fun bothSidesDeriveTheSameVerificationCode() {
        connectAToB()

        val codeOnA = verificationCodesOn(eventsA).single()
        val codeOnB = verificationCodesOn(eventsB).single()

        assertEquals(codeOnA, codeOnB)
        assertEquals(6, codeOnA.length)
        assertTrue(codeOnA.all { it.isDigit() })
    }

    @Test
    fun connectedIsNotReachedUntilBothUsersConfirm() {
        clientA.connect(peerFor(localPeerB, addressB), TransportType.BLUETOOTH)
        awaitUntil("B is asked to approve") { clientB.connectionState.value is ConnectionState.AwaitingApproval }
        clientB.acceptConnection(pendingPeerOn(clientB))
        awaitUntil("both sides show a verification code") {
            verificationCodesOn(eventsA).isNotEmpty() && verificationCodesOn(eventsB).isNotEmpty()
        }

        clientA.confirmSecurity()
        Thread.sleep(300)
        assertTrue(
            "A must wait for B",
            clientA.connectionState.value is ConnectionState.SecuringSession
        )

        clientB.confirmSecurity()
        awaitUntil("both sides are connected") {
            clientA.connectionState.value is ConnectionState.Connected &&
                clientB.connectionState.value is ConnectionState.Connected
        }
    }

    @Test
    fun rejectingTheSecurityCodeEndsTheSessionOnBothSides() {
        clientA.connect(peerFor(localPeerB, addressB), TransportType.BLUETOOTH)
        awaitUntil("B is asked to approve") { clientB.connectionState.value is ConnectionState.AwaitingApproval }
        clientB.acceptConnection(pendingPeerOn(clientB))
        awaitUntil("both sides show a verification code") {
            verificationCodesOn(eventsA).isNotEmpty() && verificationCodesOn(eventsB).isNotEmpty()
        }

        clientB.rejectSecurity()

        awaitUntil("B reports the rejection") {
            (clientB.connectionState.value as? ConnectionState.Error)?.error ==
                DirectConnectError.SecurityVerificationRejected
        }
        awaitUntil("A is told the code was rejected") {
            (clientA.connectionState.value as? ConnectionState.Error)?.error ==
                DirectConnectError.SecurityVerificationRejected
        }
    }

    /** Nothing readable may cross the wire once the session is secure. */
    @Test
    fun messagesTravelEncryptedAndArrivePlaintext() {
        connectAToB()

        clientA.sendMessage("Hello Secure Windows")
        awaitUntil("B receives the message") { messagesOn(eventsB).isNotEmpty() }

        assertEquals(listOf("Hello Secure Windows"), messagesOn(eventsB))
        val sent = transportA.sentPackets().last { it.messageType == MessageType.MESSAGE }
        assertFalse(
            "plaintext must not appear on the wire",
            String(sent.payload, StandardCharsets.UTF_8).contains("Hello Secure Windows")
        )
    }

    @Test
    fun ackTravelsEncryptedToo() {
        connectAToB()

        clientA.sendMessage("hello")
        awaitUntil("B sends an ACK") {
            transportB.sentPackets().any { it.messageType == MessageType.ACK }
        }

        val ack = transportB.sentPackets().last { it.messageType == MessageType.ACK }
        assertTrue(
            "an encrypted ACK carries a sequence number and a tag, never an empty payload",
            ack.payload.size == SecureChannel.SEQUENCE_SIZE + SecureChannel.TAG_SIZE_BYTES
        )
    }

    /** A retry must resend the very same encrypted bytes so the GCM nonce is never reused. */
    @Test
    fun retryResendsIdenticalEncryptedBytes() {
        connectAToB()

        transportB.dropNextAcks(1)
        clientA.sendMessage("retry me")

        awaitUntil("A is waiting for an ACK") { clientA.pendingAckCount() == 1 }
        awaitUntil("the retransmission is acknowledged") { clientA.pendingAckCount() == 0 }

        assertTrue(
            "a retransmission must not tear the session down",
            clientA.connectionState.value is ConnectionState.Connected
        )
        val sentMessages = transportA.sentPackets().filter { it.messageType == MessageType.MESSAGE }
        assertTrue("the message must have been retransmitted", sentMessages.size >= 2)
        for (retransmission in sentMessages.drop(1)) {
            assertArrayEquals(sentMessages[0].payload, retransmission.payload)
            assertEquals(sentMessages[0].messageId, retransmission.messageId)
        }
        assertEquals(listOf("retry me"), messagesOn(eventsB))
    }

    @Test
    fun aSecondSessionDerivesNewKeysAndANewCode() {
        connectAToB()
        val firstCode = verificationCodesOn(eventsA).single()

        clientA.disconnect()
        awaitUntil("A is disconnected") { clientA.connectionState.value is ConnectionState.Disconnected }
        awaitUntil("B is disconnected") { clientB.connectionState.value is ConnectionState.Disconnected }

        clientA.connect(peerFor(localPeerB, addressB), TransportType.BLUETOOTH)
        awaitUntil("B is asked to approve again") {
            clientB.connectionState.value is ConnectionState.AwaitingApproval
        }
        clientB.acceptConnection(pendingPeerOn(clientB))
        awaitUntil("a second code appears") { verificationCodesOn(eventsA).size == 2 }

        assertNotEquals(firstCode, verificationCodesOn(eventsA)[1])
    }

    /** Approve the connection, compare the security code, then confirm on both sides. */
    private fun connectAToB() {
        clientA.connect(peerFor(localPeerB, addressB), TransportType.BLUETOOTH)
        awaitUntil("B is asked to approve") { clientB.connectionState.value is ConnectionState.AwaitingApproval }
        clientB.acceptConnection(pendingPeerOn(clientB))

        awaitUntil("both sides are securing the session") {
            clientA.connectionState.value is ConnectionState.SecuringSession &&
                clientB.connectionState.value is ConnectionState.SecuringSession
        }
        confirmSecurityOnBothSides(expectedCodeCount = 1)

        awaitUntil("both sides are connected") {
            clientA.connectionState.value is ConnectionState.Connected &&
                clientB.connectionState.value is ConnectionState.Connected
        }
    }

    /** [expectedCodeCount] is 1 for the first session of a test, 2 for the next, and so on. */
    private fun confirmSecurityOnBothSides(expectedCodeCount: Int) {
        awaitUntil("both sides show verification code number $expectedCodeCount") {
            verificationCodesOn(eventsA).size >= expectedCodeCount &&
                verificationCodesOn(eventsB).size >= expectedCodeCount
        }
        clientA.confirmSecurity()
        clientB.confirmSecurity()
    }

    private fun verificationCodesOn(events: List<DirectConnectEvent>): List<String> =
        synchronized(events) {
            events.filterIsInstance<DirectConnectEvent.SecurityVerificationRequired>()
                .map { it.verificationCode }
        }

    private fun pendingPeerOn(client: DirectConnectClient): Peer =
        (client.connectionState.value as ConnectionState.AwaitingApproval).peer

    private fun messagesOn(events: List<DirectConnectEvent>): List<String> =
        synchronized(events) {
            events.filterIsInstance<DirectConnectEvent.MessageReceived>().map { it.message }
        }

    private fun errorsOn(events: List<DirectConnectEvent>): List<DirectConnectError> =
        synchronized(events) {
            events.filterIsInstance<DirectConnectEvent.Error>().map { it.error }
        }

    private fun localPeer(id: String, name: String): Peer = Peer(
        id = id,
        displayName = name,
        platform = PeerPlatform.ANDROID,
        availableTransports = setOf(TransportType.BLUETOOTH),
        capabilities = setOf(Capability.MESSAGE, Capability.ACK_RETRY)
    )

    /** What discovery would hand the application: a name and an address, no logical id yet. */
    private fun peerFor(remote: Peer, address: String): Peer = Peer(
        id = address,
        displayName = remote.displayName,
        platform = PeerPlatform.UNKNOWN,
        availableTransports = setOf(TransportType.BLUETOOTH),
        capabilities = emptySet(),
        transportAddress = address
    )
}
