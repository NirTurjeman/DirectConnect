# DirectConnect

**DirectConnect** is a peer-to-peer communication SDK developed as an
**Android Advanced Development** course project.

The main product is an Android SDK that allows Android applications to
discover peers, establish a connection, exchange messages, and transfer
files securely. The protocol is designed to support both:

-   **Android ↔ Android**
-   **Android ↔ Windows**

The Windows application in this repository is a companion/test peer used
to demonstrate that the protocol is cross-platform.

## Demo Videos

-   **Android demo:** [Android_VideoTest.mp4](./Android_VideoTest.mp4)
-   **Windows demo:** [Windows_VideoTest.mp4](./Windows_VideoTest.mp4)

> Keep both video files in the repository root next to this README so
> the links above work directly from Git.

## Main Features

-   Bluetooth Classic communication using RFCOMM
-   Bluetooth discovery and advertising
-   Connection request with Accept / Reject
-   Custom DirectConnect binary protocol
-   Android ↔ Android support
-   Android ↔ Windows support
-   Text messaging
-   Packet ACK and automatic retry
-   Duplicate-message suppression
-   Connection-loss handling
-   End-to-end encrypted sessions
-   ECDH P-256 key exchange
-   HKDF-SHA256 session-key derivation
-   AES-256-GCM encryption and authentication
-   6-digit security verification code
-   Secure bidirectional file transfer
-   File-transfer progress
-   SHA-256 full-file verification
-   Final delivery confirmation after the receiver successfully saves
    and verifies the file
-   JVM and .NET automated tests

## Project Structure

``` text
DirectConnect/
├── directconnect-sdk/       Android library - the main SDK
├── demo-android/            Android demo application
├── windows-test-peer/       WPF companion/test peer
├── windows-test-peer-tests/ Windows protocol/security tests
└── security-test-vectors.json
```

`directconnect-sdk` contains the reusable Android communication library.

`demo-android` is intentionally separate from the SDK. It demonstrates
how another Android application can consume the library without
containing the communication implementation itself.

`windows-test-peer` implements the same DirectConnect wire protocol in
C# and is used to test Android ↔ Windows interoperability.

## Architecture

``` text
Android Application
        |
        v
DirectConnectClient
        |
        +-- Discovery / Connection
        +-- Handshake
        +-- ACK / Retry
        +-- Secure Session
        +-- Messages
        +-- File Transfer
        |
        v
Transport
        |
        v
Bluetooth Classic RFCOMM
        |
        v
Android or Windows Peer
```

The application uses a small public API while the protocol, Bluetooth
communication, security, retries, packet framing, and file-transfer
logic remain inside the SDK.

## Bluetooth Transport

The current transport is **Bluetooth Classic RFCOMM**.

RFCOMM provides a reliable byte-stream connection over Bluetooth and
behaves similarly to a serial connection. DirectConnect builds its own
packet protocol on top of that stream.

Bluetooth service:

``` text
Service name: DirectConnect
UUID: c0dc0001-7e55-41dc-b1e7-00000000dc01
```

### Packet Format

``` text
[magic: 2 bytes]
[protocolVersion: 1 byte]
[messageType: 1 byte]
[messageId: 8 bytes]
[payloadLength: 4 bytes]
[payload: N bytes]
```

Current protocol version:

``` text
1
```

The packet reader first reads the fixed 16-byte header and then reads
exactly the declared payload length.

## Connection Flow

A connection is not considered ready immediately after the Bluetooth
socket opens.

``` text
RFCOMM connection
      |
      v
CONNECTION_REQUEST
      |
      v
ACCEPT / REJECT
      |
      v
HELLO
      |
      v
DEVICE_INFO
      |
      v
CAPABILITIES
      |
      v
SECURING_SESSION
      |
      v
CONNECTED
```

The receiving user can accept or reject the connection.

After the normal handshake, DirectConnect establishes its encrypted
session before application data can be exchanged.

## End-to-End Security

DirectConnect does not rely only on Bluetooth pairing security. It adds
its own application-layer encryption.

``` text
ECDH P-256
     |
     v
Shared Secret
     |
     v
HKDF-SHA256
     |
     v
Directional Session Keys
     |
     v
AES-256-GCM
```

### ECDH

Every connection generates a new ephemeral P-256 key pair.

Only the public key is exchanged. The private key never leaves the
device.

The public key uses the SEC1 uncompressed format:

``` text
0x04 || X (32 bytes) || Y (32 bytes)
```

Android uses the standard Java/Android EC APIs and Windows uses
`ECDiffieHellman`.

### HKDF-SHA256

The raw ECDH shared secret is not used directly as an encryption key.

HKDF-SHA256 derives separate cryptographic material for:

``` text
Initiator -> Responder
Responder -> Initiator
```

Using role-based directions also allows the same design to work for
Android ↔ Android.

### Verification Code

Both peers display the same 6-digit code during connection.

Example:

``` text
483921
```

The users compare the number and confirm it on both devices.

The application reaches `CONNECTED` only after both users confirm the
secure session.

### AES-256-GCM

Application traffic is encrypted with AES-256-GCM.

AES-GCM provides both:

-   confidentiality --- the packet contents cannot be read without the
    session key;
-   integrity/authentication --- modified encrypted data fails
    authentication.

The nonce is 12 bytes:

``` text
4-byte session/direction prefix
+
8-byte sequence number
```

Sequence numbers increase during the session and are never reused with
the same key.

## Reliable Messaging

Normal messages use packet-level ACKs.

``` text
MESSAGE
   |
   v
Receiver
   |
   v
ACK
```

If an ACK does not arrive, DirectConnect retries the packet.

A protected packet is encrypted once. Retries resend the exact same
encrypted packet rather than encrypting the same data again.

Duplicate messages are ACKed again but delivered to the application only
once.

## Secure File Transfer

DirectConnect supports encrypted file transfer in both directions:

``` text
Android -> Windows
Windows -> Android
Android -> Android
```

Files are streamed in **64 KiB chunks** instead of loading the entire
file into memory.

### File Protocol

``` text
FILE_START
    |
    v
FILE_CHUNK
FILE_CHUNK
FILE_CHUNK
    |
    v
FILE_END
    |
    v
Receiver verifies file
    |
    +-- size
    +-- all chunks
    +-- SHA-256
    +-- successful save
    |
    v
FILE_RECEIVED
```

`FILE_START` contains:

-   transfer ID
-   file name
-   file size
-   chunk size
-   number of chunks
-   SHA-256 hash of the complete source file

Every `FILE_CHUNK` is encrypted and acknowledged.

### ACK Is Not File Delivery

DirectConnect deliberately separates packet delivery from complete file
delivery.

``` text
ACK
=
one protocol packet arrived

FILE_RECEIVED
=
the complete file arrived,
passed verification,
and was successfully saved
```

Therefore the sender does **not** report success simply because all
chunks were acknowledged.

The sender moves through:

``` text
Preparing
   ->
Sending
   ->
WaitingForReceiverConfirmation
   ->
Completed
```

`Completed` is reached only after the receiver sends `FILE_RECEIVED`.

If the receiver detects a missing chunk, incorrect size, SHA-256
mismatch, or save failure, it sends `FILE_FAILED`.

## File Storage

### Android

Files are selected using Android's system document picker.

The SDK does not require broad filesystem access.

Received files are stored in the application's DirectConnect download
area.

### Windows

Received files are stored under:

``` text
Downloads\DirectConnect\
```

Incoming file names are sanitized and cannot escape the destination
directory.

Existing files are not silently overwritten.

For example:

``` text
photo.jpg
photo (1).jpg
```

## Android SDK Usage

The Android application communicates through `DirectConnectClient`.

Example:

``` kotlin
val client = DirectConnectClient(applicationContext)

client.startAdvertising()
client.startDiscovery()

client.connect(peer, TransportType.BLUETOOTH)

client.sendMessage("Hello DirectConnect")

client.disconnect()
```

The demo application is responsible for UI operations such as requesting
Android runtime permissions and opening the system file picker.

The SDK itself contains the communication implementation.

## Build and Run

### Requirements

-   Android Studio / Android SDK
-   JDK compatible with the project Gradle version
-   Physical Android device with Bluetooth
-   Windows PC with Bluetooth for Android ↔ Windows testing
-   .NET SDK for the Windows peer

Android emulators cannot be used to validate Bluetooth Classic RFCOMM
communication.

### Build Android

On Windows:

``` powershell
$env:JAVA_HOME="C:\Program Files\Android\Android Studio\jbr"
.\gradlew.bat :directconnect-sdk:test
.\gradlew.bat :demo-android:installDebug
```

On Linux/macOS:

``` bash
./gradlew :directconnect-sdk:test
```

### Verify Android Device

``` powershell
& "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" devices
```

The device should appear with status:

``` text
device
```

### Run Windows Test Peer

``` powershell
dotnet run --project windows-test-peer
```

Or open:

``` text
windows-test-peer/DirectConnect.WindowsTestPeer.csproj
```

in Visual Studio and run it.

## Android ↔ Windows Demo

1.  Turn Bluetooth on for both devices.
2.  Start the Windows test peer.
3.  Click **Start Listener**.
4.  Open DirectConnect Demo on Android.
5.  Grant the required **Nearby devices** permission.
6.  Scan for devices.
7.  Select the Windows PC and connect.
8.  Accept the connection on Windows.
9.  Compare the 6-digit security code shown on both devices.
10. Confirm the code on both sides.
11. Wait for **Secure Connected**.
12. Send a text message from Android to Windows.
13. Send a reply from Windows to Android.
14. Select and send a file.
15. Verify that the receiving side reports successful SHA-256
    verification.
16. Verify that the sender reports completion only after final receiver
    confirmation.

## Android ↔ Android Demo

Two physical Android devices are required.

1.  Install `demo-android` on both devices.
2.  Enable Bluetooth.
3.  Grant Nearby Devices permissions.
4.  On the receiving phone, press **Start Advertising**.
5.  Allow the Android discoverability request.
6.  On the other phone, press **Scan for Devices**.
7.  Select the peer and connect.
8.  Accept the connection request.
9.  Compare and confirm the 6-digit security code.
10. Wait for **Secure Connected**.
11. Exchange messages.
12. Send a file and observe transfer progress and final verification.

## Error Handling

The SDK handles expected communication failures without crashing the
host application.

Examples include:

-   missing Bluetooth permission
-   Bluetooth disabled
-   peer not found
-   connection rejected
-   connection lost
-   malformed packet
-   protocol-version mismatch
-   missing ACK
-   security verification rejected
-   key-exchange failure
-   AES-GCM authentication/decryption failure
-   replayed secure packet
-   source/destination file error
-   file-size mismatch
-   SHA-256 mismatch
-   final file-confirmation timeout

Errors are exposed through the DirectConnect event/error flow so the
host application can decide how to display them.

## Testing

The project contains JVM tests for the Android SDK and .NET tests for
Windows interoperability.

Android:

``` powershell
.\gradlew.bat :directconnect-sdk:test
```

Windows:

``` powershell
dotnet test windows-test-peer-tests
```

The test suite covers areas including:

-   packet encoding and decoding
-   malformed packets
-   stream framing and partial reads
-   message IDs
-   ACK and retry
-   duplicate suppression
-   connection-state transitions
-   ECDH shared-secret agreement
-   HKDF derivation
-   AES-GCM encryption/decryption
-   authentication failures
-   replay detection
-   verification-code agreement
-   cross-platform security vectors
-   file metadata/chunk codecs
-   file chunking
-   duplicate chunks
-   SHA-256 validation
-   file-delivery confirmation
-   file-transfer timeout/failure cases
-   encrypted file transfer

A shared `security-test-vectors.json` file is used by Android and
Windows tests to verify that both implementations interpret the
cryptographic protocol identically.

## Important Design Decisions

### SDK instead of application logic

Communication logic is inside `directconnect-sdk`, not inside the
Android demo application.

This allows the SDK to be reused by other Android applications.

### Transport-independent security

ECDH, HKDF and AES-GCM are above the transport layer.

The security design therefore does not depend on RFCOMM and can be
reused when another transport is added.

### Explicit user verification

The project does not currently maintain certificates or a persistent
trusted-peer database.

For that reason, users compare the 6-digit code on every new secure
connection.

### Streaming files

Files are transferred incrementally rather than loaded entirely into
RAM.

### Final delivery acknowledgement

A packet ACK and a successfully delivered file intentionally mean
different things.

This prevents the sender from reporting success before the receiver has
actually reconstructed, verified and saved the file.

## Current Limitations / Future Work

The current version does not yet implement:

-   Wi-Fi Direct
-   transfer resume
-   multiple simultaneous file transfers
-   folder transfer
-   automatic reconnect
-   persistent trusted peers
-   speed statistics

These are intentionally separated from the current implementation so the
core SDK remains understandable and testable.

## Technologies

### Android

-   Kotlin
-   Android SDK
-   Kotlin Coroutines
-   StateFlow / SharedFlow
-   Bluetooth Classic RFCOMM
-   Java Cryptography Architecture

### Windows

-   C#
-   .NET
-   WPF
-   32feet.NET
-   `System.Security.Cryptography`

### Security

-   ECDH P-256
-   HKDF-SHA256
-   AES-256-GCM
-   SHA-256

## Summary

DirectConnect demonstrates a reusable Android communication SDK rather
than communication logic tied to one application.

The project combines:

``` text
Peer Discovery
      +
Bluetooth RFCOMM
      +
Custom Protocol
      +
Reliable Delivery
      +
End-to-End Encryption
      +
Bidirectional File Transfer
      +
Cross-Platform Android/Windows Interoperability
```

The Android demo demonstrates how an application consumes the SDK, while
the Windows test peer demonstrates that the protocol can communicate
with a different platform implementation.
