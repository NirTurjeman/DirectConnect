namespace DirectConnect.WindowsTestPeer.Protocol;

/// <summary>
/// Copied from the Android SDK: ProtocolConstants.kt
/// </summary>
public static class ProtocolConstants
{
    public const ushort Magic = 0xDC01;
    public const int ProtocolVersion = 1;
    public const int HeaderSize = 16;
    public const int MaxPayloadSize = 1_048_576;

    public static readonly Guid ServiceUuid = Guid.Parse("c0dc0001-7e55-41dc-b1e7-00000000dc01");
    public const string ServiceName = "DirectConnect";
}

public sealed class Packet
{
    public Packet(int protocolVersion, MessageType messageType, long messageId, byte[] payload)
    {
        ProtocolVersion = protocolVersion;
        MessageType = messageType;
        MessageId = messageId;
        Payload = payload;
    }

    public int ProtocolVersion { get; }
    public MessageType MessageType { get; }
    public long MessageId { get; }
    public byte[] Payload { get; }
    public int PayloadLength => Payload.Length;
}
