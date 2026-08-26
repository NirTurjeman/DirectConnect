namespace DirectConnect.WindowsTestPeer.Protocol;

/// <summary>
/// Numeric values copied from the Android SDK MessageType.kt.
/// </summary>
public enum MessageType : byte
{
    HELLO = 0x01,
    CONNECTION_REQUEST = 0x02,
    CONNECTION_ACCEPT = 0x03,
    CONNECTION_REJECT = 0x04,
    DEVICE_INFO = 0x05,
    CAPABILITIES = 0x06,
    AUTH_REQUEST = 0x07,
    AUTH_OK = 0x08,
    MESSAGE = 0x09,
    FILE_START = 0x0A,
    FILE_CHUNK = 0x0B,
    FILE_END = 0x0C,
    ACK = 0x0D,
    NACK = 0x0E,
    PING = 0x0F,
    PONG = 0x10,
    ERROR = 0x11,
    DISCONNECT = 0x12,
    KEY_EXCHANGE = 0x13,
    SECURE_CONFIRM = 0x14,
    SECURE_REJECT = 0x15,
    FILE_RECEIVED = 0x16,
    FILE_FAILED = 0x17
}

public static class MessageTypes
{
    /// <summary>
    /// Carried inside AES-GCM once the secure session is active. The security handshake
    /// itself stays in clear text because it is what creates the keys.
    /// Must match MessageType.PROTECTED_BY_SECURE_SESSION in the Android SDK.
    /// </summary>
    private static readonly HashSet<MessageType> Protected = new()
    {
        MessageType.MESSAGE,
        MessageType.ACK,
        MessageType.PING,
        MessageType.PONG,
        MessageType.DISCONNECT,
        MessageType.FILE_START,
        MessageType.FILE_CHUNK,
        MessageType.FILE_END,
        MessageType.FILE_RECEIVED,
        MessageType.FILE_FAILED
    };

    public static bool IsProtectedBySecureSession(MessageType type) => Protected.Contains(type);
}
