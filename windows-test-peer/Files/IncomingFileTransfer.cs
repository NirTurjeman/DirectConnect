using System.IO;

namespace DirectConnect.WindowsTestPeer.Files;

public enum ChunkOutcome { Written, Duplicate, Failed }

/// <summary>
/// Receives one file: writes chunks straight to disk, then checks the reconstructed file
/// before telling the sender anything. Mirrors IncomingFileTransfer.kt.
/// </summary>
public sealed class IncomingFileTransfer : IDisposable
{
    public enum TransferState { Receiving, Verifying, Completed, Failed }

    private static readonly char[] IllegalCharacters = { '<', '>', ':', '"', '|', '?', '*' };

    private readonly HashSet<int> _receivedChunkIndexes = new();
    private FileStream? _output;

    public IncomingFileTransfer(FileMetadata metadata, string directory)
    {
        Metadata = metadata;
        Destination = UniqueFile(directory, SafeFileName(metadata.FileName));
    }

    public FileMetadata Metadata { get; }
    public string Destination { get; }
    public TransferState State { get; private set; } = TransferState.Receiving;
    public long BytesWritten { get; private set; }

    /// <summary>Opens the destination file. Returns the reason it could not be created, or null.</summary>
    public FileFailureReason? Open()
    {
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(Destination)!);
            _output = new FileStream(Destination, FileMode.CreateNew, FileAccess.Write);
            return null;
        }
        catch (Exception)
        {
            State = TransferState.Failed;
            return FileFailureReason.WRITE_FAILED;
        }
    }

    /// <summary>
    /// Written the first time a chunk arrives, Duplicate for a retransmission (which must
    /// still be acknowledged), Failed otherwise.
    /// </summary>
    public ChunkOutcome WriteChunk(int chunkIndex, byte[] data, out FileFailureReason reason)
    {
        reason = FileFailureReason.INVALID_CHUNK_INDEX;
        if (State != TransferState.Receiving)
        {
            return ChunkOutcome.Failed;
        }
        if (_receivedChunkIndexes.Contains(chunkIndex))
        {
            return ChunkOutcome.Duplicate;
        }
        if (chunkIndex != _receivedChunkIndexes.Count || chunkIndex >= Metadata.TotalChunks)
        {
            return ChunkOutcome.Failed;
        }
        if (_output == null)
        {
            reason = FileFailureReason.WRITE_FAILED;
            return ChunkOutcome.Failed;
        }

        try
        {
            _output.Write(data, 0, data.Length);
            _receivedChunkIndexes.Add(chunkIndex);
            BytesWritten += data.Length;
            return ChunkOutcome.Written;
        }
        catch (IOException)
        {
            reason = FileFailureReason.WRITE_FAILED;
            return ChunkOutcome.Failed;
        }
    }

    /// <summary>
    /// Closes the file and checks it as a whole: every chunk present, the expected size and
    /// the expected SHA-256. Only null means the file may be reported as received.
    /// </summary>
    public FileFailureReason? Verify()
    {
        State = TransferState.Verifying;
        try
        {
            _output?.Flush();
            _output?.Dispose();
        }
        catch (IOException)
        {
            State = TransferState.Failed;
            return FileFailureReason.WRITE_FAILED;
        }
        finally
        {
            _output = null;
        }

        if (_receivedChunkIndexes.Count != Metadata.TotalChunks)
        {
            State = TransferState.Failed;
            return FileFailureReason.MISSING_CHUNK;
        }
        if (new FileInfo(Destination).Length != Metadata.FileSize)
        {
            State = TransferState.Failed;
            return FileFailureReason.SIZE_MISMATCH;
        }

        byte[] actual;
        try
        {
            using var stream = File.OpenRead(Destination);
            actual = FileTransferCodec.Sha256(stream);
        }
        catch (IOException)
        {
            State = TransferState.Failed;
            return FileFailureReason.WRITE_FAILED;
        }

        if (!actual.AsSpan().SequenceEqual(Metadata.Sha256))
        {
            State = TransferState.Failed;
            return FileFailureReason.HASH_MISMATCH;
        }

        State = TransferState.Completed;
        return null;
    }

    /// <summary>Releases the file handle and removes the incomplete file.</summary>
    public void AbortAndDelete()
    {
        State = TransferState.Failed;
        Dispose();
        _receivedChunkIndexes.Clear();
        try
        {
            if (File.Exists(Destination))
            {
                File.Delete(Destination);
            }
        }
        catch (IOException)
        {
            // The file is being discarded anyway.
        }
    }

    public void Dispose()
    {
        try { _output?.Dispose(); } catch (IOException) { }
        _output = null;
    }

    /// <summary>
    /// An incoming name is never a path. Only the base name is kept, so "..\\..\\evil.exe"
    /// becomes "evil.exe" and can never escape the download folder.
    /// </summary>
    public static string SafeFileName(string name)
    {
        string baseName = name;
        int slash = baseName.LastIndexOfAny(new[] { '/', '\\' });
        if (slash >= 0)
        {
            baseName = baseName[(slash + 1)..];
        }

        var cleaned = new string(baseName
            .Where(c => c >= 0x20 && Array.IndexOf(IllegalCharacters, c) < 0)
            .ToArray()).Trim().TrimEnd('.');

        if (cleaned.Length == 0 || cleaned == "." || cleaned == "..")
        {
            return "file";
        }
        return cleaned.Length > 150 ? cleaned[..150] : cleaned;
    }

    /// <summary>Never silently overwrites: "photo.jpg" becomes "photo (1).jpg".</summary>
    public static string UniqueFile(string directory, string fileName)
    {
        string candidate = Path.Combine(directory, fileName);
        if (!File.Exists(candidate))
        {
            return candidate;
        }

        string stem = Path.GetFileNameWithoutExtension(fileName);
        string extension = Path.GetExtension(fileName);
        for (int counter = 1; counter < 10_000; counter++)
        {
            string next = Path.Combine(directory, $"{stem} ({counter}){extension}");
            if (!File.Exists(next))
            {
                return next;
            }
        }
        return Path.Combine(directory, $"{stem} ({Guid.NewGuid():N}){extension}");
    }
}
