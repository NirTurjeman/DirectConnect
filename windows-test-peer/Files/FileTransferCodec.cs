using System.Buffers.Binary;
using System.IO;
using System.Security.Cryptography;
using System.Text;

namespace DirectConnect.WindowsTestPeer.Files;

/// <summary>Why a receiver could not accept a file. Values must match the Android SDK.</summary>
public enum FileFailureReason : byte
{
    MALFORMED_START = 1,
    UNKNOWN_TRANSFER = 2,
    INVALID_CHUNK_INDEX = 3,
    MISSING_CHUNK = 4,
    SIZE_MISMATCH = 5,
    HASH_MISMATCH = 6,
    WRITE_FAILED = 7,
    REJECTED = 8
}

public sealed class FileMetadata
{
    public FileMetadata(
        byte[] transferId,
        string fileName,
        long fileSize,
        int chunkSize,
        int totalChunks,
        byte[] sha256)
    {
        TransferId = transferId;
        FileName = fileName;
        FileSize = fileSize;
        ChunkSize = chunkSize;
        TotalChunks = totalChunks;
        Sha256 = sha256;
    }

    public byte[] TransferId { get; }
    public string FileName { get; }
    public long FileSize { get; }
    public int ChunkSize { get; }
    public int TotalChunks { get; }
    public byte[] Sha256 { get; }
}

public sealed class FileChunk
{
    public FileChunk(byte[] transferId, int chunkIndex, byte[] data)
    {
        TransferId = transferId;
        ChunkIndex = chunkIndex;
        Data = data;
    }

    public byte[] TransferId { get; }
    public int ChunkIndex { get; }
    public byte[] Data { get; }
}

/// <summary>
/// Payload layouts for the FILE_* packets, identical to the Android SDK. Everything is big
/// endian and the transfer id travels as its 16 raw UUID bytes.
///
/// FILE_START: transferId 16 | fileSize 8 | chunkSize 4 | totalChunks 4 | sha256 32 | nameLength 2 | name N
/// FILE_CHUNK: transferId 16 | chunkIndex 4 | data N
/// FILE_END / FILE_RECEIVED: transferId 16
/// FILE_FAILED: transferId 16 | reasonCode 1
/// </summary>
public static class FileTransferCodec
{
    public const int ChunkSize = 64 * 1024;
    public const int TransferIdSize = 16;
    public const int Sha256Size = 32;
    private const int StartFixedSize = TransferIdSize + 8 + 4 + 4 + Sha256Size + 2;
    private const int ChunkHeaderSize = TransferIdSize + 4;

    public static int TotalChunks(long fileSize, int chunkSize) =>
        (int)((fileSize + chunkSize - 1) / chunkSize);

    public static byte[] EncodeFileStart(FileMetadata metadata)
    {
        var name = Encoding.UTF8.GetBytes(metadata.FileName);
        var payload = new byte[StartFixedSize + name.Length];
        var span = payload.AsSpan();
        metadata.TransferId.CopyTo(span[..TransferIdSize]);
        BinaryPrimitives.WriteInt64BigEndian(span.Slice(16, 8), metadata.FileSize);
        BinaryPrimitives.WriteInt32BigEndian(span.Slice(24, 4), metadata.ChunkSize);
        BinaryPrimitives.WriteInt32BigEndian(span.Slice(28, 4), metadata.TotalChunks);
        metadata.Sha256.CopyTo(span.Slice(32, Sha256Size));
        BinaryPrimitives.WriteUInt16BigEndian(span.Slice(64, 2), (ushort)name.Length);
        name.CopyTo(span[StartFixedSize..]);
        return payload;
    }

    public static FileMetadata DecodeFileStart(byte[] payload)
    {
        if (payload.Length < StartFixedSize)
        {
            throw new InvalidDataException("FILE_START payload is too short");
        }

        var span = payload.AsSpan();
        var transferId = span[..TransferIdSize].ToArray();
        long fileSize = BinaryPrimitives.ReadInt64BigEndian(span.Slice(16, 8));
        int chunkSize = BinaryPrimitives.ReadInt32BigEndian(span.Slice(24, 4));
        int totalChunks = BinaryPrimitives.ReadInt32BigEndian(span.Slice(28, 4));
        var sha256 = span.Slice(32, Sha256Size).ToArray();
        int nameLength = BinaryPrimitives.ReadUInt16BigEndian(span.Slice(64, 2));

        if (fileSize < 0) throw new InvalidDataException($"Negative file size: {fileSize}");
        if (chunkSize <= 0) throw new InvalidDataException($"Invalid chunk size: {chunkSize}");
        if (totalChunks < 0) throw new InvalidDataException($"Invalid chunk count: {totalChunks}");
        if (totalChunks != TotalChunks(fileSize, chunkSize))
        {
            throw new InvalidDataException("Chunk count does not match the file size");
        }
        if (payload.Length - StartFixedSize != nameLength)
        {
            throw new InvalidDataException("FILE_START name length does not match the payload");
        }

        return new FileMetadata(
            transferId,
            Encoding.UTF8.GetString(span.Slice(StartFixedSize, nameLength)),
            fileSize,
            chunkSize,
            totalChunks,
            sha256);
    }

    public static byte[] EncodeFileChunk(byte[] transferId, int chunkIndex, byte[] data, int length)
    {
        var payload = new byte[ChunkHeaderSize + length];
        transferId.CopyTo(payload.AsSpan(0, TransferIdSize));
        BinaryPrimitives.WriteInt32BigEndian(payload.AsSpan(TransferIdSize, 4), chunkIndex);
        Buffer.BlockCopy(data, 0, payload, ChunkHeaderSize, length);
        return payload;
    }

    public static FileChunk DecodeFileChunk(byte[] payload)
    {
        if (payload.Length < ChunkHeaderSize)
        {
            throw new InvalidDataException("FILE_CHUNK payload is too short");
        }

        var transferId = payload.AsSpan(0, TransferIdSize).ToArray();
        int chunkIndex = BinaryPrimitives.ReadInt32BigEndian(payload.AsSpan(TransferIdSize, 4));
        if (chunkIndex < 0) throw new InvalidDataException($"Negative chunk index: {chunkIndex}");
        var data = payload.AsSpan(ChunkHeaderSize).ToArray();
        return new FileChunk(transferId, chunkIndex, data);
    }

    public static byte[] NewTransferId()
    {
        var id = new byte[TransferIdSize];
        RandomNumberGenerator.Fill(id);
        return id;
    }

    public static byte[] DecodeTransferId(byte[] payload)
    {
        if (payload.Length < TransferIdSize)
        {
            throw new InvalidDataException("Payload does not contain a transfer id");
        }
        return payload.AsSpan(0, TransferIdSize).ToArray();
    }

    public static byte[] EncodeFileFailed(byte[] transferId, FileFailureReason reason)
    {
        var payload = new byte[TransferIdSize + 1];
        transferId.CopyTo(payload.AsSpan(0, TransferIdSize));
        payload[TransferIdSize] = (byte)reason;
        return payload;
    }

    public static FileFailureReason DecodeFileFailedReason(byte[] payload)
    {
        if (payload.Length < TransferIdSize + 1)
        {
            throw new InvalidDataException("FILE_FAILED payload is too short");
        }
        byte code = payload[TransferIdSize];
        if (!Enum.IsDefined(typeof(FileFailureReason), code))
        {
            throw new InvalidDataException($"Unknown failure reason: {code}");
        }
        return (FileFailureReason)code;
    }

    /// <summary>Streams the whole file so a large file is never held in memory.</summary>
    public static byte[] Sha256(Stream input)
    {
        using var sha = SHA256.Create();
        return sha.ComputeHash(input);
    }

    public static bool SameTransfer(byte[] a, byte[] b) => a.AsSpan().SequenceEqual(b);

    public static string ShortId(byte[] transferId) =>
        Convert.ToHexString(transferId.AsSpan(0, 4)).ToLowerInvariant();
}
