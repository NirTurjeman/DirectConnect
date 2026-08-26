using System.Buffers.Binary;
using System.Security.Cryptography;
using DirectConnect.WindowsTestPeer.Protocol;

namespace DirectConnect.WindowsTestPeer.Security;

public sealed class DecryptionFailedException : Exception
{
    public DecryptionFailedException(string message) : base(message) { }
}

public sealed class ReplayDetectedException : Exception
{
    public ReplayDetectedException(string message) : base(message) { }
}

/// <summary>
/// AES-256-GCM for one session, matching the Android SDK byte for byte.
///
/// A secured packet keeps the normal DirectConnect envelope and carries
/// sequenceNumber (8 bytes, big endian) || ciphertext || tag (16 bytes) as its payload.
/// The nonce is noncePrefix (4 bytes) || sequenceNumber (8 bytes).
/// </summary>
public sealed class SecureChannel : IDisposable
{
    public const int TagSize = 16;
    public const int NonceSize = 12;
    public const int SequenceSize = 8;
    public const long MaxSequence = long.MaxValue - 1;
    private const int AdditionalDataSize = 18;

    private readonly byte[] _transmitNoncePrefix;
    private readonly byte[] _receiveNoncePrefix;
    private AesGcm? _transmit;
    private AesGcm? _receive;
    private long _transmitSequence;
    private long _highestReceivedSequence;

    public SecureChannel(SessionKeys keys)
    {
        _transmit = new AesGcm(keys.TransmitKey, TagSize);
        _receive = new AesGcm(keys.ReceiveKey, TagSize);
        _transmitNoncePrefix = (byte[])keys.TransmitNoncePrefix.Clone();
        _receiveNoncePrefix = (byte[])keys.ReceiveNoncePrefix.Clone();
    }

    public Packet Encrypt(Packet packet)
    {
        var transmit = _transmit ?? throw new InvalidOperationException("Secure channel already disposed");
        if (_transmitSequence >= MaxSequence)
        {
            throw new InvalidOperationException("Transmit sequence exhausted; the session must be closed");
        }

        long sequence = ++_transmitSequence;
        var ciphertext = new byte[packet.Payload.Length];
        var tag = new byte[TagSize];
        transmit.Encrypt(
            Nonce(_transmitNoncePrefix, sequence),
            packet.Payload,
            ciphertext,
            tag,
            AdditionalData(packet.MessageType, packet.MessageId, sequence));

        var payload = new byte[SequenceSize + ciphertext.Length + TagSize];
        BinaryPrimitives.WriteInt64BigEndian(payload.AsSpan(0, SequenceSize), sequence);
        Buffer.BlockCopy(ciphertext, 0, payload, SequenceSize, ciphertext.Length);
        Buffer.BlockCopy(tag, 0, payload, SequenceSize + ciphertext.Length, TagSize);

        return new Packet(packet.ProtocolVersion, packet.MessageType, packet.MessageId, payload);
    }

    public Packet Decrypt(Packet packet)
    {
        var receive = _receive ?? throw new InvalidOperationException("Secure channel already disposed");
        if (packet.Payload.Length < SequenceSize + TagSize)
        {
            throw new DecryptionFailedException("Secured payload is too short");
        }

        long sequence = BinaryPrimitives.ReadInt64BigEndian(packet.Payload.AsSpan(0, SequenceSize));
        if (sequence <= _highestReceivedSequence)
        {
            throw new ReplayDetectedException($"Sequence {sequence} was already accepted");
        }

        int ciphertextLength = packet.Payload.Length - SequenceSize - TagSize;
        var plaintext = new byte[ciphertextLength];
        try
        {
            receive.Decrypt(
                Nonce(_receiveNoncePrefix, sequence),
                packet.Payload.AsSpan(SequenceSize, ciphertextLength),
                packet.Payload.AsSpan(SequenceSize + ciphertextLength, TagSize),
                plaintext,
                AdditionalData(packet.MessageType, packet.MessageId, sequence));
        }
        catch (CryptographicException)
        {
            throw new DecryptionFailedException($"GCM authentication failed for sequence {sequence}");
        }

        _highestReceivedSequence = sequence;
        return new Packet(packet.ProtocolVersion, packet.MessageType, packet.MessageId, plaintext);
    }

    public void Dispose()
    {
        _transmit?.Dispose();
        _receive?.Dispose();
        _transmit = null;
        _receive = null;
        Array.Clear(_transmitNoncePrefix);
        Array.Clear(_receiveNoncePrefix);
    }

    /// <summary>
    /// The header fields a receiver must be able to trust. They travel in clear text,
    /// so authenticating them here means they cannot be changed without the tag failing.
    /// </summary>
    public static byte[] AdditionalData(MessageType messageType, long messageId, long sequence)
    {
        var data = new byte[AdditionalDataSize];
        data[0] = ProtocolConstants.ProtocolVersion;
        data[1] = (byte)messageType;
        BinaryPrimitives.WriteInt64BigEndian(data.AsSpan(2, 8), messageId);
        BinaryPrimitives.WriteInt64BigEndian(data.AsSpan(10, 8), sequence);
        return data;
    }

    public static byte[] Nonce(byte[] prefix, long sequence)
    {
        var nonce = new byte[NonceSize];
        Buffer.BlockCopy(prefix, 0, nonce, 0, prefix.Length);
        BinaryPrimitives.WriteInt64BigEndian(nonce.AsSpan(prefix.Length, SequenceSize), sequence);
        return nonce;
    }
}
