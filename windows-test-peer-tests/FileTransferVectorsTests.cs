using DirectConnect.WindowsTestPeer.Files;
using DirectConnect.WindowsTestPeer.Protocol;
using DirectConnect.WindowsTestPeer.Security;
using Xunit;

namespace DirectConnect.WindowsTestPeer.Tests;

/// <summary>
/// The file transfer half of the shared vectors. Android asserts the same values, so the
/// two implementations cannot disagree about the FILE_* wire format.
/// </summary>
public class FileTransferVectorsTests
{
    private static readonly Dictionary<string, string> Vectors = SharedTestVectors.Load();

    [Fact]
    public void FileStartEncodingMatches()
    {
        var metadata = new FileMetadata(
            Bytes("fileTransferId"),
            Vectors["fileName"],
            long.Parse(Vectors["fileSize"]),
            int.Parse(Vectors["fileChunkSize"]),
            int.Parse(Vectors["fileTotalChunks"]),
            Bytes("fileSha256"));

        Assert.Equal(Vectors["fileStartPayload"], Hex(FileTransferCodec.EncodeFileStart(metadata)));

        var decoded = FileTransferCodec.DecodeFileStart(Bytes("fileStartPayload"));
        Assert.Equal(Vectors["fileName"], decoded.FileName);
        Assert.Equal(long.Parse(Vectors["fileSize"]), decoded.FileSize);
        Assert.Equal(int.Parse(Vectors["fileTotalChunks"]), decoded.TotalChunks);
        Assert.Equal(Vectors["fileSha256"], Hex(decoded.Sha256));
        Assert.Equal(Vectors["fileTransferId"], Hex(decoded.TransferId));
    }

    [Fact]
    public void ChunkSizeMatchesAndroid()
    {
        Assert.Equal(Vectors["fileChunkSize"], FileTransferCodec.ChunkSize.ToString());
        Assert.Equal(65_536, FileTransferCodec.ChunkSize);
    }

    [Fact]
    public void FileChunkEncodingMatches()
    {
        var data = Bytes("fileChunkData");
        var encoded = FileTransferCodec.EncodeFileChunk(
            Bytes("fileTransferId"), int.Parse(Vectors["fileChunkIndex"]), data, data.Length);

        Assert.Equal(Vectors["fileChunkPayload"], Hex(encoded));

        var decoded = FileTransferCodec.DecodeFileChunk(Bytes("fileChunkPayload"));
        Assert.Equal(Vectors["fileTransferId"], Hex(decoded.TransferId));
        Assert.Equal(int.Parse(Vectors["fileChunkIndex"]), decoded.ChunkIndex);
        Assert.Equal(Vectors["fileChunkData"], Hex(decoded.Data));
    }

    [Fact]
    public void FileEndAndFileReceivedEncodingMatch()
    {
        Assert.Equal(Vectors["fileEndPayload"], Vectors["fileTransferId"]);
        Assert.Equal(
            Vectors["fileTransferId"],
            Hex(FileTransferCodec.DecodeTransferId(Bytes("fileEndPayload"))));
        Assert.Equal(
            Vectors["fileTransferId"],
            Hex(FileTransferCodec.DecodeTransferId(Bytes("fileReceivedPayload"))));
    }

    [Fact]
    public void FileFailedEncodingMatches()
    {
        var encoded = FileTransferCodec.EncodeFileFailed(
            Bytes("fileTransferId"), FileFailureReason.HASH_MISMATCH);

        Assert.Equal(Vectors["fileFailedPayload"], Hex(encoded));
        Assert.Equal(
            FileFailureReason.HASH_MISMATCH,
            FileTransferCodec.DecodeFileFailedReason(Bytes("fileFailedPayload")));
        Assert.Equal(
            Vectors["fileFailedReasonHashMismatch"],
            ((byte)FileFailureReason.HASH_MISMATCH).ToString());
    }

    [Fact]
    public void Sha256RepresentationMatches()
    {
        var content = new byte[long.Parse(Vectors["fileSize"])];
        for (int i = 0; i < content.Length; i++)
        {
            content[i] = (byte)(i % 251);
        }

        using var stream = new MemoryStream(content);
        Assert.Equal(Vectors["fileSha256"], Hex(FileTransferCodec.Sha256(stream)));
    }

    /// <summary>Windows produces the exact encrypted FILE_CHUNK that Android recorded.</summary>
    [Fact]
    public void EncryptedFileChunkMatches()
    {
        var keys = new SessionKeys(
            transmitKey: Bytes("initiatorToResponderKey"),
            receiveKey: Bytes("responderToInitiatorKey"),
            transmitNoncePrefix: Bytes("initiatorToResponderNoncePrefix"),
            receiveNoncePrefix: Bytes("responderToInitiatorNoncePrefix"),
            verificationCode: Vectors["verificationCode"]);

        using var channel = new SecureChannel(keys);
        var sealedPacket = channel.Encrypt(new Packet(
            ProtocolConstants.ProtocolVersion,
            MessageType.FILE_CHUNK,
            long.Parse(Vectors["fileChunkMessageId"]),
            Bytes("fileChunkPayload")));

        Assert.Equal(Vectors["encryptedFileChunkPayload"], Hex(sealedPacket.Payload));
    }

    /// <summary>And decrypts the one Android encrypted.</summary>
    [Fact]
    public void EncryptedFileChunkDecrypts()
    {
        var keys = new SessionKeys(
            transmitKey: Bytes("responderToInitiatorKey"),
            receiveKey: Bytes("initiatorToResponderKey"),
            transmitNoncePrefix: Bytes("responderToInitiatorNoncePrefix"),
            receiveNoncePrefix: Bytes("initiatorToResponderNoncePrefix"),
            verificationCode: Vectors["verificationCode"]);

        using var channel = new SecureChannel(keys);
        var opened = channel.Decrypt(new Packet(
            ProtocolConstants.ProtocolVersion,
            MessageType.FILE_CHUNK,
            long.Parse(Vectors["fileChunkMessageId"]),
            Bytes("encryptedFileChunkPayload")));

        Assert.Equal(Vectors["fileChunkPayload"], Hex(opened.Payload));
    }

    [Fact]
    public void FileMessageTypeCodesMatchAndroid()
    {
        Assert.Equal(0x0A, (int)MessageType.FILE_START);
        Assert.Equal(0x0B, (int)MessageType.FILE_CHUNK);
        Assert.Equal(0x0C, (int)MessageType.FILE_END);
        Assert.Equal(0x16, (int)MessageType.FILE_RECEIVED);
        Assert.Equal(0x17, (int)MessageType.FILE_FAILED);
        Assert.True(MessageTypes.IsProtectedBySecureSession(MessageType.FILE_CHUNK));
        Assert.True(MessageTypes.IsProtectedBySecureSession(MessageType.FILE_START));
    }

    private static byte[] Bytes(string key) => SharedTestVectors.HexToBytes(Vectors[key]);

    private static string Hex(byte[] bytes) => Convert.ToHexString(bytes).ToLowerInvariant();
}
