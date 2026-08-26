using DirectConnect.WindowsTestPeer.Files;
using Xunit;

namespace DirectConnect.WindowsTestPeer.Tests;

public class IncomingFileTransferTests : IDisposable
{
    private const int ChunkSize = 16;

    private readonly string _directory =
        Path.Combine(Path.GetTempPath(), "dc-tests-" + Guid.NewGuid().ToString("N"));

    private readonly byte[] _content = Enumerable.Range(1, 40).Select(i => (byte)i).ToArray();

    public IncomingFileTransferTests() => Directory.CreateDirectory(_directory);

    public void Dispose()
    {
        try { Directory.Delete(_directory, recursive: true); } catch (IOException) { }
    }

    [Fact]
    public void WritesEveryChunkAndVerifiesTheFile()
    {
        using var transfer = Start(_content);

        int index = 0;
        foreach (var chunk in ChunksOf(_content))
        {
            Assert.Equal(ChunkOutcome.Written, transfer.WriteChunk(index++, chunk, out _));
        }

        Assert.Null(transfer.Verify());
        Assert.Equal(IncomingFileTransfer.TransferState.Completed, transfer.State);
        Assert.Equal(_content, File.ReadAllBytes(transfer.Destination));
    }

    /// <summary>A retransmitted chunk is acknowledged again but never written twice.</summary>
    [Fact]
    public void DuplicateChunkIsWrittenOnlyOnce()
    {
        using var transfer = Start(_content);
        var chunks = ChunksOf(_content).ToList();

        Assert.Equal(ChunkOutcome.Written, transfer.WriteChunk(0, chunks[0], out _));
        Assert.Equal(ChunkOutcome.Duplicate, transfer.WriteChunk(0, chunks[0], out _));
        Assert.Equal(ChunkSize, transfer.BytesWritten);

        Assert.Equal(ChunkOutcome.Written, transfer.WriteChunk(1, chunks[1], out _));
        Assert.Equal(ChunkOutcome.Written, transfer.WriteChunk(2, chunks[2], out _));

        Assert.Null(transfer.Verify());
        Assert.Equal(_content, File.ReadAllBytes(transfer.Destination));
    }

    [Fact]
    public void AMissingChunkFailsVerification()
    {
        using var transfer = Start(_content);
        var chunks = ChunksOf(_content).ToList();

        transfer.WriteChunk(0, chunks[0], out _);
        transfer.WriteChunk(1, chunks[1], out _);

        Assert.Equal(FileFailureReason.MISSING_CHUNK, transfer.Verify());
    }

    [Fact]
    public void ACorruptedChunkFailsTheHashCheck()
    {
        using var transfer = Start(_content);
        var chunks = ChunksOf(_content).ToList();
        chunks[1][0]++;

        for (int i = 0; i < chunks.Count; i++)
        {
            transfer.WriteChunk(i, chunks[i], out _);
        }

        Assert.Equal(FileFailureReason.HASH_MISMATCH, transfer.Verify());
    }

    [Fact]
    public void AnOutOfOrderChunkIndexIsRejected()
    {
        using var transfer = Start(_content);
        var chunks = ChunksOf(_content).ToList();

        Assert.Equal(ChunkOutcome.Failed, transfer.WriteChunk(2, chunks[2], out var reason));
        Assert.Equal(FileFailureReason.INVALID_CHUNK_INDEX, reason);
    }

    [Fact]
    public void AbortDeletesThePartialFile()
    {
        using var transfer = Start(_content);
        transfer.WriteChunk(0, ChunksOf(_content).First(), out _);

        transfer.AbortAndDelete();

        Assert.False(File.Exists(transfer.Destination));
    }

    [Fact]
    public void SafeFileNameKeepsOnlyTheBaseName()
    {
        Assert.Equal("something.exe", IncomingFileTransfer.SafeFileName(@"..\..\something.exe"));
        Assert.Equal("passwd", IncomingFileTransfer.SafeFileName("../../../etc/passwd"));
        Assert.Equal("photo.jpg", IncomingFileTransfer.SafeFileName(@"C:\Users\bob\photo.jpg"));
        Assert.Equal("file", IncomingFileTransfer.SafeFileName(".."));
        Assert.Equal("file", IncomingFileTransfer.SafeFileName("   "));
    }

    [Fact]
    public void UniqueFileNeverOverwritesAnExistingFile()
    {
        File.WriteAllText(Path.Combine(_directory, "photo.jpg"), "first");

        var second = IncomingFileTransfer.UniqueFile(_directory, "photo.jpg");
        Assert.Equal("photo (1).jpg", Path.GetFileName(second));

        File.WriteAllText(second, "second");
        Assert.Equal(
            "photo (2).jpg",
            Path.GetFileName(IncomingFileTransfer.UniqueFile(_directory, "photo.jpg")));
    }

    [Fact]
    public void ATransferNeverEscapesItsDirectory()
    {
        var metadata = MetadataFor(_content, @"..\..\escape.txt");
        using var transfer = new IncomingFileTransfer(metadata, _directory);

        Assert.Equal(_directory, Path.GetDirectoryName(transfer.Destination));
        Assert.Equal("escape.txt", Path.GetFileName(transfer.Destination));
    }

    private IncomingFileTransfer Start(byte[] content)
    {
        var transfer = new IncomingFileTransfer(MetadataFor(content), _directory);
        Assert.Null(transfer.Open());
        return transfer;
    }

    private static FileMetadata MetadataFor(byte[] content, string fileName = "payload.bin")
    {
        using var stream = new MemoryStream(content);
        return new FileMetadata(
            FileTransferCodec.NewTransferId(),
            fileName,
            content.Length,
            ChunkSize,
            FileTransferCodec.TotalChunks(content.Length, ChunkSize),
            FileTransferCodec.Sha256(stream));
    }

    private static IEnumerable<byte[]> ChunksOf(byte[] content)
    {
        for (int offset = 0; offset < content.Length; offset += ChunkSize)
        {
            yield return content.Skip(offset).Take(ChunkSize).ToArray();
        }
    }
}
