namespace DirectConnect.WindowsTestPeer.Files;

/// <summary>
/// Sender-side state for one file.
///
/// A packet ACK only says a FILE_CHUNK arrived. FILE_RECEIVED says the whole file arrived,
/// passed its checks and was saved, which is why WaitingForReceiverConfirmation sits between
/// the last ACK and Completed.
/// </summary>
public sealed class OutgoingFileTransfer
{
    public enum TransferState { Preparing, Sending, WaitingForReceiverConfirmation, Completed, Failed }

    public OutgoingFileTransfer(byte[] transferId, string filePath, string fileName, long fileSize)
    {
        TransferId = transferId;
        FilePath = filePath;
        FileName = fileName;
        FileSize = fileSize;
    }

    public byte[] TransferId { get; }
    public string FilePath { get; }
    public string FileName { get; }
    public long FileSize { get; }
    public TransferState State { get; set; } = TransferState.Preparing;
    public long BytesSent { get; set; }

    /// <summary>The chunk currently waiting for its packet ACK.</summary>
    public long AwaitedChunkMessageId { get; set; } = -1;
    public TaskCompletionSource<bool>? ChunkAcknowledged { get; set; }

    /// <summary>Completed when the receiver reports FILE_RECEIVED or FILE_FAILED.</summary>
    public TaskCompletionSource<FileFailureReason?> ReceiverConfirmation { get; } =
        new(TaskCreationOptions.RunContinuationsAsynchronously);

    public void OnPacketAcknowledged(long messageId)
    {
        if (messageId == AwaitedChunkMessageId)
        {
            ChunkAcknowledged?.TrySetResult(true);
        }
    }

    public void Cancel()
    {
        State = TransferState.Failed;
        ChunkAcknowledged?.TrySetResult(false);
        ReceiverConfirmation.TrySetResult(FileFailureReason.REJECTED);
    }
}
