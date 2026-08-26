# DirectConnect

DirectConnect is a peer-to-peer communication SDK for an Android Advanced Development course project.

It is designed primarily for Android, but the architecture supports both **Android ↔ Android** and **Android ↔ Windows** peers over a shared protocol.

## Current status: Phase 3B

Phase 2 added **real Android ↔ Android communication over Bluetooth Classic RFCOMM**.
Phase 3 hardened that session handling and made the Windows test peer a full protocol partner.
Phase 3A added **application-layer end-to-end encryption** to the DirectConnect session.
Phase 3B adds **secure bidirectional file transfer** on top of it.

Working now:

- Bluetooth permissions detection (the demo app requests them)
- Bluetooth adapter / enabled checks
- RFCOMM advertising (listen)
- Bluetooth discovery (bonded devices + scan)
- Connection request / Accept / Reject
- DirectConnect handshake (`HELLO`, `DEVICE_INFO`, `CAPABILITIES`)
- Text messages
- Automatic ACK
- Retry if ACK is missing (2 second timeout, 3 retries)
- Duplicate suppression, so a retransmission is ACKed again but shown once
- Delivery failure after maximum retries
- Connection-loss detection that keeps working across repeated sessions
- Ephemeral ECDH P-256 key exchange on every connection
- HKDF-SHA256 directional session keys
- A 6-digit verification code both users confirm
- AES-256-GCM encryption of application traffic
- Encrypted file transfer in both directions, with SHA-256 verification
- Clean disconnect

**Not implemented yet:**

- Wi-Fi Direct
- Transfer resume, several files at once, folders
- Reconnect
- Speed statistics

## Project structure

```text
DirectConnect/
├── directconnect-sdk/     Android library (the SDK)
├── demo-android/          Android demo app
└── windows-test-peer/     Simple WPF Bluetooth test peer
```

## Architecture

```text
Application (demo-android)
        │  requests runtime permissions
        ▼
DirectConnectClient          ← public API
        │
        ├── ConnectionStateMachine
        ├── AckManager + retry loop
        ├── RecentMessageIds        (duplicate suppression)
        ├── PacketEncoder
        ├── PacketStreamReader → PacketDecoder
        │
        ▼
   Transport interface
        └── BluetoothTransport      (RFCOMM)
```

`PacketStreamReader` only does framing: it reads the 16-byte header, asks
`PacketDecoder` how long the payload is, reads exactly that many bytes and then hands
the whole packet to `PacketDecoder`. All validation lives in `PacketDecoder`.

Only `MESSAGE` requires an ACK. Handshake packets are request/response, so they are
not tracked by `AckManager`; `MessageType.requiresAck` says exactly that.

### Binary packet format

RFCOMM is a byte stream, so the reader always reads the 16-byte header first, then exactly `payloadLength` bytes:

```text
[magic: 2 bytes = 0xDC01]
[protocolVersion: 1 byte]
[messageType: 1 byte]
[messageId: 8 bytes]
[payloadLength: 4 bytes]
[payload: N bytes]
```

Current protocol version: `1`.

Bluetooth service UUID: `c0dc0001-7e55-41dc-b1e7-00000000dc01`  
Service name: `DirectConnect`

### Peer identity

`Peer.id` is the logical DirectConnect id the peer reports in `DEVICE_INFO`.
`Peer.transportAddress` is how the current transport reaches it (a Bluetooth address).
Discovery fills both with the Bluetooth address, because the logical id is only known
after the handshake. `connect(peer)` always resolves `transportAddress`, so a peer stays
connectable after `DEVICE_INFO` has replaced its id.

### Connection flow (Bluetooth)

```text
Phone A                          Phone B (advertising)
discover ──────────────────────►
connect RFCOMM ────────────────► accept socket
CONNECTION_REQUEST ────────────►
                            ConnectionRequested dialog
                         user taps Accept
◄────────────── CONNECTION_ACCEPT
HELLO / DEVICE_INFO / CAPABILITIES
                         CONNECTED
MESSAGE ───────────────────────►
◄────────────────────────── ACK
```

## Security architecture

DirectConnect encrypts its own traffic. Bluetooth RFCOMM may already be link-encrypted
through pairing, but that protection belongs to the transport and stops at the radio.
The secure session below is built by DirectConnect itself, so it is independent of the
transport and will work unchanged over Wi-Fi Direct later.

```text
ECDH P-256
   -> both sides agree on a shared secret without ever sending it

HKDF-SHA256
   -> turns that secret into separate keys for each direction

AES-256-GCM
   -> encrypts and authenticates DirectConnect traffic

Verification code
   -> protects against an unauthenticated man-in-the-middle key exchange
```

### Where it sits in the handshake

```text
CONNECTION_REQUEST / CONNECTION_ACCEPT
HELLO / DEVICE_INFO / CAPABILITIES
        |
        v
   SECURING_SESSION
        KEY_EXCHANGE  both ways
        derive the same keys
        show the same 6-digit code
        both users confirm
        SECURE_CONFIRM  both ways
        |
        v
     CONNECTED
```

`CONNECTED` is never reached until both users confirm. If either side presses reject,
`SECURE_REJECT` is sent and the session closes.

### Key exchange

Every connection generates a **new** ephemeral P-256 key pair, and the private key never
leaves the device. Only the public key is sent, as the 65-byte SEC1 uncompressed point:

```text
0x04 || X (32 bytes, big endian) || Y (32 bytes, big endian)
```

Android uses `KeyPairGenerator("EC")` with `secp256r1` and `KeyAgreement("ECDH")`.
Windows uses `ECDiffieHellman` with `ECCurve.NamedCurves.nistP256`.

### Key derivation

The raw ECDH secret is never used as an AES key. It goes through HKDF-SHA256:

```text
salt = SHA-256("DirectConnect v1 salt" || initiatorPublicKey || responderPublicKey)
PRK  = HKDF-Extract(salt, sharedSecret)
```

The salt binds the derivation to this exact pair of ephemeral keys, so no two sessions
can derive the same material. Four values are then expanded from the PRK:

```text
"DirectConnect v1 initiator-to-responder key"     32 bytes
"DirectConnect v1 initiator-to-responder nonce"    4 bytes
"DirectConnect v1 responder-to-initiator key"     32 bytes
"DirectConnect v1 responder-to-initiator nonce"    4 bytes
```

Labels are role based rather than platform based, so the same scheme works for
Android to Android as well as Android to Windows. The initiator is whoever sent
`CONNECTION_REQUEST`; the Windows peer is always the responder.

Each side transmits with its own direction's key and receives with the other's.

### Verification code

```text
code = HKDF-Expand(PRK, "DirectConnect v1 verification", 4 bytes)
       read as a big-endian uint32, mod 1000000, padded to 6 digits
```

Because it comes from the shared secret and both public keys, an attacker sitting in the
middle with two different ECDH exchanges cannot make both devices display the same code.
This is what the two users are checking when they compare the number.

### Record format

Secured packets keep the normal DirectConnect envelope. Only the payload changes:

```text
[sequenceNumber: 8 bytes big endian]
[ciphertext: N bytes]
[GCM tag: 16 bytes]
```

The 12-byte nonce is `noncePrefix (4) || sequenceNumber (8)`. The prefix is different per
direction and per session, and the sequence number never repeats within a direction, so a
nonce can never be reused with the same key. If the sequence were ever to run out the
session is closed rather than reusing a nonce.

The additional authenticated data is the stable header, identical on both platforms:

```text
protocolVersion (1) || messageType (1) || messageId (8) || sequenceNumber (8)
```

Those fields travel in clear text, so authenticating them means they cannot be modified
without the tag failing.

### What is encrypted

`MESSAGE`, `ACK`, `PING`, `PONG` and `DISCONNECT` are encrypted once the secure session is
active. The security handshake itself (`KEY_EXCHANGE`, `SECURE_CONFIRM`, `SECURE_REJECT`)
stays in clear text because it is what creates the keys. Protected traffic arriving before
the keys exist is refused rather than accepted in the clear.

### Retries and nonce reuse

A protected packet is encrypted exactly once, and the **encrypted** packet is what the ACK
tracker stores. A retransmission therefore re-sends identical bytes with the same sequence
number, so the same nonce is never used for a second encryption.

### Replay

The receiver keeps the highest accepted sequence number per direction and rejects anything
at or below it. RFCOMM delivers in order, so a strictly increasing sequence is enough and
no replay window is needed.

### Session cleanup

On disconnect or any security failure the ephemeral private key, the session keys, the
nonce prefixes, the sequence counters, the confirmation flags, the pending ACK packets and
the recent message ids are all dropped. A reconnect performs a completely new ECDH
exchange and shows a new verification code.

### Cross-platform test vectors

`security-test-vectors.json` holds one recorded session: fixed test keys, the ECDH secret,
the HKDF output, the directional keys, the verification code, the nonce, the AAD and one
AES-GCM ciphertext. Both the Android tests and the Windows tests assert against that same
file, so neither implementation can drift from the other.

### Not covered by this phase

There is no persistent identity, no certificates and no trusted-peer store, so the
verification code must be compared by the two users on every connection.

## File transfer

A file is sent over the same secure session as messages, so every file packet is encrypted
and authenticated by the existing AES-GCM channel. `sendFile()` before the secure session
exists is refused with `SecureSessionRequired`.

```text
FILE_START
   -> metadata: transferId, name, size, chunkSize, totalChunks, SHA-256 of the whole file

FILE_CHUNK
   -> 64 KiB of file, acknowledged and retried like any reliable packet

FILE_END
   -> the sender has finished transmitting

FILE_RECEIVED
   -> the receiver verified and successfully saved the complete file

FILE_FAILED
   -> the receiver could not accept it, with a short reason code
```

### ACK is not the same as delivered

This is the important distinction in this phase.

```text
ACK             a single protocol packet arrived
FILE_RECEIVED   the entire file arrived, passed its checks, and was saved
```

The sender therefore goes through an explicit waiting state:

```text
Preparing -> Sending -> WaitingForReceiverConfirmation -> Completed
```

`Completed` is only reached when `FILE_RECEIVED` arrives. Every chunk being acknowledged
is *not* enough, because at that moment the receiver has still not flushed the file,
checked its size or checked its hash. If neither `FILE_RECEIVED` nor `FILE_FAILED` arrives
within 30 seconds, the transfer fails with `FinalConfirmationTimeout`.

The receiving side runs:

```text
Receiving -> Verifying -> Completed
```

and only answers after all four checks pass: every chunk present, correct size, correct
SHA-256, file closed successfully.

### Chunking and reliability

Chunks are 64 KiB (`FileTransferCodec.CHUNK_SIZE`, one named constant). The sender sends one
chunk, waits for its packet ACK, then sends the next, so nothing is ever held in memory
beyond a single chunk buffer.

`FILE_CHUNK` is the second packet type with `requiresAck = true`, so it uses the existing
retry mechanism. As with messages, a chunk is encrypted **once** and the encrypted packet is
what gets retried, so a retransmission re-sends identical bytes and never reuses an AES-GCM
nonce. Because the retransmission carries a sequence number that was already accepted, the
secure channel keeps a small window of recent sequence numbers and decrypts it again; the
receiver then recognises the chunk index it already wrote, skips the write and acknowledges
again. The file is never written twice.

### Wire format

All values are big endian, and the transfer id is 16 raw UUID bytes so both platforms read
it identically.

```text
FILE_START:  transferId 16 | fileSize 8 | chunkSize 4 | totalChunks 4 | sha256 32 | nameLength 2 | name N
FILE_CHUNK:  transferId 16 | chunkIndex 4 | data N
FILE_END:    transferId 16
FILE_RECEIVED: transferId 16
FILE_FAILED: transferId 16 | reasonCode 1
```

These payloads are what goes into AES-GCM, so the file name is never visible on the
transport.

### Where files are saved

Android writes into the app's own Downloads folder
(`getExternalFilesDir(DIRECTORY_DOWNLOADS)/DirectConnect`), so no storage permission is
needed. Files are chosen for sending with the system picker (`ACTION_OPEN_DOCUMENT`), so the
SDK never needs filesystem access of its own.

Windows saves into `Downloads\DirectConnect\`, creating it if needed.

Both sides sanitise the incoming name to its base name only, so a name like
`..\..\something.exe` becomes `something.exe` and can never escape the download folder.
An existing file is never overwritten: `photo.jpg` becomes `photo (1).jpg`.

### Limits in this phase

One outgoing and one incoming transfer at a time; a second `sendFile()` is refused with
`TransferAlreadyInProgress`. There is no resume: if the link drops mid transfer both sides
fail the transfer, close their file handles and delete the partial file. The Windows peer
waits for chunk ACKs but does not retransmit; retry is implemented in the Android SDK, which
is the graded product.

## Usage

```kotlin
val client = DirectConnectClient(applicationContext)

client.startAdvertising()
client.startDiscovery()
client.connect(peer, TransportType.BLUETOOTH)
client.acceptConnection(peer)
client.sendMessage("Hello")
client.disconnect()
```

The SDK never requests runtime permissions itself. If they are missing it emits `DirectConnectError.PermissionDenied`.

## Phase 2 Android ↔ Android Bluetooth Test

Use two physical Android phones. Emulators cannot test Bluetooth Classic.

1. Build and install the demo app on both phones:

   ```text
   gradlew.bat :demo-android:installDebug
   ```

   (`./gradlew` on Linux and macOS.)

   Or open the project in Android Studio and Run on each device.

2. On both phones, open **DirectConnect Demo**.
3. When Android asks for **Nearby devices** (and on older Android, Location), tap **Allow**.
4. Turn **Bluetooth** on for both phones.
5. **Phone B** (receiver): tap **Start Advertising**. Allow the system prompt to make the device discoverable for **120 seconds**. The screen should show `Bluetooth Listener: Active` and `Discoverable: requested` / `yes`. If you deny that prompt, the RFCOMM listener stays on, but Phone A may only find Phone B if the phones are already bonded.
6. **Phone A** (caller): tap **Scan for Devices**.
7. On Phone A, find Phone B in **Nearby Devices** and tap **Connect**.
8. On Phone B, a dialog appears: `"<name> wants to connect"`. Tap **Accept**.
9. Both phones show a **Secure connection** dialog with the same 6-digit code.
   Check that the numbers match, then tap **Confirm** on both.
10. Both screens should show **Secure Connected**.
11. On Phone A type a message and tap **Send**. It should appear on Phone B.
12. On Phone B send a reply. It should appear on Phone A.
13. Tap **Send File**, choose a file, and watch the progress on both phones.
    The sender only shows "Transfer completed" after the receiver has verified the SHA-256.
14. Tap **Disconnect** on either phone. Both should leave the chat screen.

### How to test rejection

1. Phone B is advertising. Phone A scans and taps **Connect**.
2. On Phone B tap **Reject**.
3. Phone A should show a connection-rejected error and not enter the chat screen.

### If discovery finds nothing

- Confirm Phone B is still advertising.
- Confirm both phones granted Nearby devices permission.
- Keep the phones a few meters apart, not in battery-saver airplane Bluetooth limits.
- Bonded devices also appear even without a live scan; the other phone still must be advertising for `connect()` to succeed.

## Planned later

| Transport     | Android ↔ Android | Android ↔ Windows | Status         |
|---------------|-------------------|-------------------|----------------|
| Bluetooth     | Yes               | Test peer (WPF)   | Implemented    |
| Wi-Fi Direct  | Planned           | Planned           | Not started    |
| Auto select   | Yes               | Yes               | Bluetooth only |

Later phases: encryption, file transfer, reconnect, diagnostics.

## Windows test peer

`windows-test-peer` is a small WPF app used only to test the Android SDK. It is not a Windows SDK.

```text
dotnet run --project windows-test-peer
```

Or open `windows-test-peer/DirectConnect.WindowsTestPeer.csproj` in Visual Studio.

1. On Windows, turn Bluetooth on and click **Start Listener**.
   Radio metadata from 32feet is only logged as a diagnostic; the real test is whether
   `BluetoothListener.Start()` succeeds, so a missing radio report never blocks the listener.
   If `Start()` fails, the app shows the exception type, message, HResult and inner exception.
2. Make the PC discoverable in Windows Bluetooth settings if the tablet cannot see it.
3. On the Android tablet, start a scan and connect to the Windows PC.
4. Accept the connection dialog on Windows.
5. Compare the 6-digit security code shown on both devices and confirm on both.
6. Send messages both ways.
7. Use **Select File** then **Send File** on either side. The receiver shows progress,
   then "Received successfully, SHA-256 verified", and **Open Folder** reveals the file in
   `Downloads\DirectConnect\`.

## Tests

Unit tests run on the JVM and do not need a physical device:

```text
gradlew.bat :directconnect-sdk:test
```

Windows tests (public key encoding, ECDH, HKDF, directional keys, verification code,
nonce format, AAD and AES-GCM, all against the shared vectors):

```text
dotnet test windows-test-peer-tests
```

Covered:

- Packet encoding / decoding / malformed packets
- Stream framing, partial reads, multiple packets in one stream
- Invalid payload length
- Unique message IDs
- ACK matching, retry with the same message ID, failure after max retries
- Only `MESSAGE` requires an ACK
- Recent-message-id cache and its eviction
- FILE_START / FILE_CHUNK / FILE_END / FILE_FAILED codec round trips
- Chunk splitting for empty, small, exact-boundary and multi-chunk files
- SHA-256 of a stream, including the empty file
- Duplicate chunk written once, out-of-order chunk rejected, missing chunk detected
- Corrupted file fails the hash check, wrong size fails before the hash
- Incoming names cannot escape the download folder and never overwrite
- ECDH shared secret symmetry and a fresh key pair per session
- HKDF against RFC 5869 test case 1, plus deterministic derivation
- Directional keys differ, and a new session derives different keys
- AES-GCM round trip, modified ciphertext, modified tag, modified AAD and wrong key
- Same plaintext under different sequence numbers gives different ciphertext
- Replayed and out-of-order sequence numbers are rejected
- Connection request / accept / reject state
- Protocol version mismatch
- AUTO transport selection

`SessionFlowTest` runs two `DirectConnectClient` instances against each other through
`FakeTransport`, an in-memory stand-in for a socket. Bytes still pass through the real
encoder and decoder. It covers:

- Full connection: request → approve → handshake → both sides `Connected`
- The connected peer keeps its transport address after `DEVICE_INFO`
- A message is received once and the ACK clears the pending entry
- A dropped ACK causes a retransmission that is ACKed again but delivered once
- Reject ends the session locally instead of reporting a local error
- Connection loss is still detected after an earlier local disconnect
- Both sides derive the same verification code
- CONNECTED is not reached until both users confirm
- Rejecting the code ends the session on both sides
- Messages travel encrypted and arrive as plaintext, ACKs are encrypted too
- A retry re-sends identical encrypted bytes
- A second session derives new keys and shows a new code
- A file arrives verified and saved: empty, small and multi-chunk
- FILE_START and FILE_CHUNK are encrypted on the wire
- Every chunk acknowledged is still not Completed until FILE_RECEIVED arrives
- FILE_RECEIVED completes the sender, FILE_FAILED fails it
- A missing final confirmation fails the transfer after the timeout
- A lost chunk ACK resends identical encrypted bytes and writes the chunk once
- Disconnecting mid transfer fails it and leaves no partial file
#   D i r e c t C o n n e c t  
 