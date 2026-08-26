using System.Buffers.Binary;
using System.IO;
using System.Text;

namespace DirectConnect.WindowsTestPeer.Protocol;

/// <summary>
/// Big-endian packet encode/decode. Matches Android PacketEncoder / PacketStreamReader.
/// Layout: [magic:2][version:1][type:1][messageId:8][payloadLength:4][payload:N]
/// </summary>
public static class PacketCodec
{
    public static byte[] Encode(Packet packet)
    {
        if (packet.Payload.Length > ProtocolConstants.MaxPayloadSize)
        {
            throw new InvalidDataException("Payload exceeds maximum size");
        }

        var bytes = new byte[ProtocolConstants.HeaderSize + packet.Payload.Length];
        BinaryPrimitives.WriteUInt16BigEndian(bytes.AsSpan(0, 2), ProtocolConstants.Magic);
        bytes[2] = (byte)packet.ProtocolVersion;
        bytes[3] = (byte)packet.MessageType;
        BinaryPrimitives.WriteInt64BigEndian(bytes.AsSpan(4, 8), packet.MessageId);
        BinaryPrimitives.WriteInt32BigEndian(bytes.AsSpan(12, 4), packet.Payload.Length);
        if (packet.Payload.Length > 0)
        {
            Buffer.BlockCopy(packet.Payload, 0, bytes, ProtocolConstants.HeaderSize, packet.Payload.Length);
        }
        return bytes;
    }

    public static async Task<Packet?> ReadPacketAsync(Stream stream, CancellationToken cancellationToken)
    {
        var header = new byte[ProtocolConstants.HeaderSize];
        var headerRead = await ReadFullyAsync(stream, header, cancellationToken);
        if (headerRead == 0)
        {
            return null;
        }
        if (headerRead < ProtocolConstants.HeaderSize)
        {
            throw new InvalidDataException($"Stream ended after {headerRead} of {ProtocolConstants.HeaderSize} header bytes");
        }

        var magic = BinaryPrimitives.ReadUInt16BigEndian(header.AsSpan(0, 2));
        if (magic != ProtocolConstants.Magic)
        {
            throw new InvalidDataException($"Invalid magic: 0x{magic:x}");
        }

        int protocolVersion = header[2];
        byte typeCode = header[3];
        long messageId = BinaryPrimitives.ReadInt64BigEndian(header.AsSpan(4, 8));
        int payloadLength = BinaryPrimitives.ReadInt32BigEndian(header.AsSpan(12, 4));

        if (payloadLength < 0)
        {
            throw new InvalidDataException($"Negative payload length: {payloadLength}");
        }
        if (payloadLength > ProtocolConstants.MaxPayloadSize)
        {
            throw new InvalidDataException($"Payload length {payloadLength} exceeds maximum {ProtocolConstants.MaxPayloadSize}");
        }

        var payload = Array.Empty<byte>();
        if (payloadLength > 0)
        {
            payload = new byte[payloadLength];
            var payloadRead = await ReadFullyAsync(stream, payload, cancellationToken);
            if (payloadRead < payloadLength)
            {
                throw new InvalidDataException("Stream ended before payload was complete");
            }
        }

        if (protocolVersion != ProtocolConstants.ProtocolVersion)
        {
            throw new InvalidDataException($"Protocol version mismatch: expected {ProtocolConstants.ProtocolVersion}, got {protocolVersion}");
        }

        if (!Enum.IsDefined(typeof(MessageType), typeCode))
        {
            throw new InvalidDataException($"Unknown message type: {typeCode}");
        }

        return new Packet(protocolVersion, (MessageType)typeCode, messageId, payload);
    }

    public static byte[] EncodePeerInfo(string peerId, string displayName, string platform = "WINDOWS")
    {
        var text = string.Join("\n", ProtocolConstants.ProtocolVersion.ToString(), peerId, displayName, platform);
        return Encoding.UTF8.GetBytes(text);
    }

    public static PeerInfo DecodePeerInfo(byte[] payload)
    {
        var lines = Encoding.UTF8.GetString(payload).Split('\n');
        if (lines.Length < 4)
        {
            throw new InvalidDataException("Peer info payload must have 4 lines");
        }
        if (!int.TryParse(lines[0], out var version))
        {
            throw new InvalidDataException("Invalid protocol version in payload");
        }
        return new PeerInfo(version, lines[1], lines[2], lines[3]);
    }

    public static byte[] EncodeHello() => Encoding.UTF8.GetBytes(ProtocolConstants.ProtocolVersion.ToString());

    public static int DecodeHello(byte[] payload)
    {
        if (!int.TryParse(Encoding.UTF8.GetString(payload).Trim(), out var version))
        {
            throw new InvalidDataException("Invalid HELLO payload");
        }
        return version;
    }

    public static byte[] EncodeCapabilities() => Encoding.UTF8.GetBytes("ACK_RETRY,MESSAGE");

    public static byte[] EncodeError(string name) => Encoding.UTF8.GetBytes(name);

    private static async Task<int> ReadFullyAsync(Stream stream, byte[] buffer, CancellationToken cancellationToken)
    {
        int offset = 0;
        while (offset < buffer.Length)
        {
            int read = await stream.ReadAsync(buffer.AsMemory(offset, buffer.Length - offset), cancellationToken);
            if (read == 0)
            {
                return offset;
            }
            offset += read;
        }
        return offset;
    }
}

public readonly record struct PeerInfo(int ProtocolVersion, string PeerId, string DisplayName, string Platform);
