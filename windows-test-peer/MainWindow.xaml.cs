using System.Diagnostics;
using System.IO;
using System.Text;
using System.Windows;
using DirectConnect.WindowsTestPeer.Bluetooth;
using DirectConnect.WindowsTestPeer.Files;
using DirectConnect.WindowsTestPeer.Protocol;
using DirectConnect.WindowsTestPeer.Security;

namespace DirectConnect.WindowsTestPeer;

public partial class MainWindow : Window
{
    private const int MaxRememberedMessageIds = 256;
    private static readonly TimeSpan ChunkAckTimeout = TimeSpan.FromSeconds(15);
    private static readonly TimeSpan FinalConfirmationTimeout = TimeSpan.FromSeconds(30);

    private readonly RfcommServer _server = new();
    private readonly string _peerId = "windows-" + Environment.MachineName;
    private readonly string _displayName = Environment.MachineName;
    private readonly HashSet<long> _deliveredMessageIds = new();
    private readonly Queue<long> _deliveredMessageIdOrder = new();
    private long _nextMessageId = 1;
    private bool _connected;
    private string _remoteName = "";
    private readonly SemaphoreSlim _dispatchLock = new(1, 1);
    private string? _selectedFilePath;
    private OutgoingFileTransfer? _outgoingTransfer;
    private IncomingFileTransfer? _incomingTransfer;
    private string? _lastSavedFile;
    private KeyExchange? _keyExchange;
    private SessionKeys? _sessionKeys;
    private SecureChannel? _secureChannel;
    private bool _localSecurityConfirmed;
    private bool _remoteSecurityConfirmed;

    public MainWindow()
    {
        InitializeComponent();
        _server.Log += (_, line) => AppendLog(line);
        _server.PacketReceived += (_, packet) => Dispatcher.InvokeAsync(() => HandlePacket(packet));
        _server.DeviceConnected += (_, name) => Dispatcher.Invoke(() =>
        {
            _remoteName = name;
            SetConnection("Waiting");
            SetConnectedDevice(name);
        });
        _server.Disconnected += (_, _) => Dispatcher.Invoke(OnDisconnected);
        _server.Failed += (_, message) => Dispatcher.Invoke(() =>
        {
            AppendLog("[BT] " + message);
            if (!_server.IsListening)
            {
                StartListenerButton.IsEnabled = true;
                SetListener("Inactive");
            }
            MessageBox.Show(this, message, "DirectConnect", MessageBoxButton.OK, MessageBoxImage.Warning);
        });

        Closed += (_, _) => _server.Dispose();
        RefreshBluetoothStatus();
        SetListener("Inactive");
        SetConnection("Disconnected");
        SetConnectedDevice("-");
        StartListenerButton.IsEnabled = true;
        AppendLog("Press Start Listener to open the DirectConnect RFCOMM service.");
    }

    private async void StartListener_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            RefreshBluetoothStatus();
            await _server.StartListenerAsync();
            BluetoothStatusText.Text = "Bluetooth: RFCOMM available";
            SetListener("Active");
            SetConnection("Waiting");
            StartListenerButton.IsEnabled = false;
            AppendLog("Waiting for Android...");
        }
        catch (Exception error)
        {
            StartListenerButton.IsEnabled = true;
            SetListener("Inactive");
            AppendLog("[BT] Start Listener failed with " + error.GetType().Name);
            MessageBox.Show(
                this,
                error.GetType().FullName + "\n" + error.Message + "\nHResult=0x" + error.HResult.ToString("X8"),
                "BluetoothListener.Start() failed",
                MessageBoxButton.OK,
                MessageBoxImage.Warning);
        }
    }

    private async void Send_Click(object sender, RoutedEventArgs e)
    {
        var text = MessageInput.Text.Trim();
        if (text.Length == 0 || !_connected)
        {
            return;
        }

        try
        {
            long id = _nextMessageId++;
            await Dispatch(new Packet(
                ProtocolConstants.ProtocolVersion,
                MessageType.MESSAGE,
                id,
                Encoding.UTF8.GetBytes(text)));
            AppendLog("Windows: " + text);
            MessageInput.Clear();
        }
        catch (Exception error)
        {
            AppendLog("[TX] send failed: " + error.Message);
        }
    }

    private async void Disconnect_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            if (_server.IsConnected)
            {
                await SendSimple(MessageType.DISCONNECT, Array.Empty<byte>());
            }
        }
        catch
        {
            // Best-effort DISCONNECT packet.
        }

        await _server.DisconnectAsync();
    }

    private void ClearLog_Click(object sender, RoutedEventArgs e)
    {
        LogBox.Clear();
    }

    private async void HandlePacket(Packet packet)
    {
        try
        {
            var opened = await OpenIfProtected(packet);
            if (opened == null)
            {
                return;
            }
            packet = opened;

            switch (packet.MessageType)
            {
                case MessageType.CONNECTION_REQUEST:
                    await OnConnectionRequest(packet);
                    break;
                case MessageType.HELLO:
                    AppendLog("[RX] HELLO");
                    await SendSimple(MessageType.HELLO, PacketCodec.EncodeHello());
                    SetConnection("Approval");
                    break;
                case MessageType.DEVICE_INFO:
                    AppendLog("[RX] DEVICE_INFO");
                    var info = PacketCodec.DecodePeerInfo(packet.Payload);
                    _remoteName = info.DisplayName;
                    SetConnectedDevice(_remoteName);
                    await SendSimple(MessageType.DEVICE_INFO, PacketCodec.EncodePeerInfo(_peerId, _displayName));
                    break;
                case MessageType.CAPABILITIES:
                    AppendLog("[RX] CAPABILITIES");
                    await SendSimple(MessageType.CAPABILITIES, PacketCodec.EncodeCapabilities());
                    await BeginSecuringSession();
                    break;
                case MessageType.KEY_EXCHANGE:
                    await OnKeyExchange(packet);
                    break;
                case MessageType.SECURE_CONFIRM:
                    AppendLog("[RX] SECURE_CONFIRM");
                    _remoteSecurityConfirmed = true;
                    AppendLog("[SEC] remote peer confirmed the verification code");
                    ActivateSecureSessionIfReady();
                    break;
                case MessageType.SECURE_REJECT:
                    AppendLog("[RX] SECURE_REJECT");
                    AppendLog("[SEC] remote peer rejected the verification code");
                    await _server.DisconnectAsync();
                    break;
                case MessageType.MESSAGE:
                    AppendLog($"[RX] MESSAGE #{packet.MessageId}");
                    if (IsFirstDelivery(packet.MessageId))
                    {
                        AppendLog("Android: " + Encoding.UTF8.GetString(packet.Payload));
                    }
                    else
                    {
                        AppendLog($"[RX] duplicate #{packet.MessageId}, not shown again");
                    }
                    await Dispatch(new Packet(
                        ProtocolConstants.ProtocolVersion,
                        MessageType.ACK,
                        packet.MessageId,
                        Array.Empty<byte>()));
                    break;
                case MessageType.ACK:
                    AppendLog($"ACK received #{packet.MessageId}");
                    _outgoingTransfer?.OnPacketAcknowledged(packet.MessageId);
                    break;
                case MessageType.FILE_START:
                    await OnFileStart(packet);
                    break;
                case MessageType.FILE_CHUNK:
                    await OnFileChunk(packet);
                    break;
                case MessageType.FILE_END:
                    await OnFileEnd(packet);
                    break;
                case MessageType.FILE_RECEIVED:
                    AppendLog("[FILE] FILE_RECEIVED");
                    _outgoingTransfer?.ReceiverConfirmation.TrySetResult(null);
                    break;
                case MessageType.FILE_FAILED:
                    var failure = FileTransferCodec.DecodeFileFailedReason(packet.Payload);
                    AppendLog("[FILE] the receiver reported " + failure);
                    _outgoingTransfer?.ReceiverConfirmation.TrySetResult(failure);
                    break;
                case MessageType.DISCONNECT:
                    AppendLog("[RX] DISCONNECT");
                    await _server.DisconnectAsync();
                    break;
                case MessageType.ERROR:
                    AppendLog("[RX] ERROR " + Encoding.UTF8.GetString(packet.Payload));
                    await _server.DisconnectAsync();
                    break;
                default:
                    AppendLog("[RX] " + packet.MessageType);
                    break;
            }
        }
        catch (Exception error)
        {
            AppendLog("[RX] protocol error: " + error.Message);
            await _server.DisconnectAsync();
        }
    }

    private async Task OnConnectionRequest(Packet packet)
    {
        AppendLog("[RX] CONNECTION_REQUEST");
        var info = PacketCodec.DecodePeerInfo(packet.Payload);
        if (info.ProtocolVersion != ProtocolConstants.ProtocolVersion)
        {
            AppendLog("[RX] protocol version mismatch");
            try
            {
                await SendSimple(MessageType.ERROR, PacketCodec.EncodeError("PROTOCOL_VERSION_MISMATCH"));
            }
            catch
            {
            }
            await _server.DisconnectAsync();
            return;
        }

        _remoteName = info.DisplayName;
        SetConnectedDevice(_remoteName);
        SetConnection("Approval");

        var result = MessageBox.Show(
            this,
            $"{info.DisplayName} wants to connect.\n\nYes = Accept\nNo = Reject",
            "DirectConnect",
            MessageBoxButton.YesNo,
            MessageBoxImage.Question);

        if (result == MessageBoxResult.Yes)
        {
            await SendSimple(MessageType.CONNECTION_ACCEPT, Array.Empty<byte>());
            AppendLog("Connection accepted");
            SetConnection("Approval");
        }
        else
        {
            try
            {
                await SendSimple(MessageType.CONNECTION_REJECT, Array.Empty<byte>());
            }
            catch
            {
            }
            await _server.DisconnectAsync();
        }
    }

    private async Task<long> SendSimple(MessageType type, byte[] payload)
    {
        long messageId = Interlocked.Increment(ref _nextMessageId);
        await Dispatch(new Packet(ProtocolConstants.ProtocolVersion, type, messageId, payload));
        return messageId;
    }

    /// <summary>
    /// The single outgoing path: a protected packet is encrypted exactly once here. The lock
    /// keeps the AES-GCM sequence numbers in order when a file is being sent from a
    /// background task while the UI thread is answering packets.
    /// </summary>
    private async Task Dispatch(Packet plaintext)
    {
        await _dispatchLock.WaitAsync();
        try
        {
            var channel = _secureChannel;
            if (channel != null && MessageTypes.IsProtectedBySecureSession(plaintext.MessageType))
            {
                AppendLog($"[TX] encrypted {plaintext.MessageType} #{plaintext.MessageId}");
                await _server.SendAsync(channel.Encrypt(plaintext));
                return;
            }

            AppendLog($"[TX] {plaintext.MessageType} #{plaintext.MessageId}");
            await _server.SendAsync(plaintext);
        }
        finally
        {
            _dispatchLock.Release();
        }
    }

    /// <summary>
    /// Protected traffic is only accepted through the secure channel. Before the keys exist
    /// there is nothing to decrypt with, so only a plaintext DISCONNECT is honoured and
    /// application data in the clear is refused.
    /// </summary>
    private async Task<Packet?> OpenIfProtected(Packet packet)
    {
        if (!MessageTypes.IsProtectedBySecureSession(packet.MessageType))
        {
            return packet;
        }

        if (_secureChannel == null)
        {
            if (packet.MessageType == MessageType.DISCONNECT)
            {
                return packet;
            }

            AppendLog($"[SEC] {packet.MessageType} arrived without a secure session");
            await _server.DisconnectAsync();
            return null;
        }

        try
        {
            AppendLog($"[RX] encrypted {packet.MessageType} #{packet.MessageId}");
            return _secureChannel.Decrypt(packet);
        }
        catch (ReplayDetectedException error)
        {
            AppendLog("[SEC] " + error.Message);
            await _server.DisconnectAsync();
            return null;
        }
        catch (DecryptionFailedException error)
        {
            AppendLog("[SEC] " + error.Message);
            await _server.DisconnectAsync();
            return null;
        }
    }

    private async Task BeginSecuringSession()
    {
        SetConnection("Securing");
        _keyExchange = new KeyExchange();
        AppendLog("[SEC] ECDH key pair generated");
        await SendSimple(MessageType.KEY_EXCHANGE, _keyExchange.PublicKey);
    }

    private async Task OnKeyExchange(Packet packet)
    {
        AppendLog("[RX] KEY_EXCHANGE");
        var exchange = _keyExchange;
        if (exchange == null)
        {
            AppendLog("[SEC] unexpected KEY_EXCHANGE");
            await _server.DisconnectAsync();
            return;
        }

        AppendLog("[SEC] remote public key received");
        try
        {
            var sharedSecret = exchange.ComputeSharedSecret(packet.Payload);
            _sessionKeys = KeyDerivation.DeriveSessionKeys(
                sharedSecret,
                initiatorPublicKey: packet.Payload,
                responderPublicKey: exchange.PublicKey,
                isInitiator: false);
        }
        catch (Exception error)
        {
            AppendLog("[SEC] key derivation failed: " + error.GetType().Name);
            await _server.DisconnectAsync();
            return;
        }
        finally
        {
            exchange.Dispose();
            _keyExchange = null;
        }

        AppendLog("[SEC] session keys derived");
        AppendLog("[SEC] verification code ready");
        await AskUserToVerify(_sessionKeys!.VerificationCode);
    }

    private async Task AskUserToVerify(string code)
    {
        var result = MessageBox.Show(
            this,
            $"Security verification\n\n{code}\n\nDoes this code match Android?\n\nYes = Confirm\nNo = Reject",
            "DirectConnect",
            MessageBoxButton.YesNo,
            MessageBoxImage.Question);

        if (result == MessageBoxResult.Yes)
        {
            _localSecurityConfirmed = true;
            AppendLog("[SEC] local user confirmed the verification code");
            await SendSimple(MessageType.SECURE_CONFIRM, Array.Empty<byte>());
            ActivateSecureSessionIfReady();
        }
        else
        {
            AppendLog("[SEC] local user rejected the verification code");
            try
            {
                await SendSimple(MessageType.SECURE_REJECT, Array.Empty<byte>());
            }
            catch
            {
                // The peer may already be gone; the session ends either way.
            }

            await _server.DisconnectAsync();
        }
    }

    private void ActivateSecureSessionIfReady()
    {
        if (!_localSecurityConfirmed || !_remoteSecurityConfirmed || _sessionKeys == null)
        {
            return;
        }

        _secureChannel = new SecureChannel(_sessionKeys);
        _sessionKeys = null;
        _connected = true;
        SendButton.IsEnabled = true;
        SendFileButton.IsEnabled = _selectedFilePath != null;
        SetConnection("Secure Connected");
        AppendLog("[SEC] secure session confirmed");
    }

    private void ClearSecurityState()
    {
        _keyExchange?.Dispose();
        _keyExchange = null;
        _secureChannel?.Dispose();
        _secureChannel = null;
        _sessionKeys = null;
        _localSecurityConfirmed = false;
        _remoteSecurityConfirmed = false;
    }

    /// <summary>
    /// Android resends a MESSAGE with the same id when its ACK was lost.
    /// The resend is acknowledged again but must only be shown once.
    /// </summary>
    private bool IsFirstDelivery(long messageId)
    {
        if (!_deliveredMessageIds.Add(messageId))
        {
            return false;
        }
        _deliveredMessageIdOrder.Enqueue(messageId);
        if (_deliveredMessageIdOrder.Count > MaxRememberedMessageIds)
        {
            _deliveredMessageIds.Remove(_deliveredMessageIdOrder.Dequeue());
        }
        return true;
    }

    // ---------- file transfer ----------

    public static string DownloadFolder =>
        Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.UserProfile),
            "Downloads",
            "DirectConnect");

    private void SelectFile_Click(object sender, RoutedEventArgs e)
    {
        var dialog = new Microsoft.Win32.OpenFileDialog { Title = "Select a file to send" };
        if (dialog.ShowDialog(this) != true)
        {
            return;
        }

        _selectedFilePath = dialog.FileName;
        SelectedFileText.Text = Path.GetFileName(_selectedFilePath);
        SendFileButton.IsEnabled = _connected;
    }

    private async void SendFile_Click(object sender, RoutedEventArgs e)
    {
        if (_selectedFilePath == null)
        {
            return;
        }
        if (_secureChannel == null || !_connected)
        {
            MessageBox.Show(this, "Connect securely first.", "DirectConnect", MessageBoxButton.OK, MessageBoxImage.Information);
            return;
        }
        if (_outgoingTransfer != null)
        {
            MessageBox.Show(this, "Another transfer is already running.", "DirectConnect", MessageBoxButton.OK, MessageBoxImage.Information);
            return;
        }

        var info = new FileInfo(_selectedFilePath);
        var transfer = new OutgoingFileTransfer(
            FileTransferCodec.NewTransferId(), info.FullName, info.Name, info.Length);
        _outgoingTransfer = transfer;
        SendFileButton.IsEnabled = false;

        try
        {
            await Task.Run(() => RunOutgoingTransfer(transfer));
        }
        catch (Exception error)
        {
            AppendLog("[FILE] transfer failed: " + error.Message);
            ShowTransferStatus("Transfer failed: " + transfer.FileName);
        }
        finally
        {
            _outgoingTransfer = null;
            SendFileButton.IsEnabled = _connected && _selectedFilePath != null;
        }
    }

    /// <summary>
    /// Sends metadata, then one chunk at a time waiting for each packet ACK, then FILE_END.
    /// The transfer is only Completed once the receiver sends FILE_RECEIVED.
    /// </summary>
    private async Task RunOutgoingTransfer(OutgoingFileTransfer transfer)
    {
        byte[] hash;
        using (var hashStream = File.OpenRead(transfer.FilePath))
        {
            hash = FileTransferCodec.Sha256(hashStream);
        }

        int totalChunks = FileTransferCodec.TotalChunks(transfer.FileSize, FileTransferCodec.ChunkSize);
        var metadata = new FileMetadata(
            transfer.TransferId, transfer.FileName, transfer.FileSize,
            FileTransferCodec.ChunkSize, totalChunks, hash);

        AppendLog($"[FILE] start transfer id={FileTransferCodec.ShortId(transfer.TransferId)} name={transfer.FileName} size={transfer.FileSize}");
        ShowTransferStatus($"Sending {transfer.FileName}", 0, visible: true);
        await SendSimple(MessageType.FILE_START, FileTransferCodec.EncodeFileStart(metadata));
        transfer.State = OutgoingFileTransfer.TransferState.Sending;

        using (var input = File.OpenRead(transfer.FilePath))
        {
            var buffer = new byte[FileTransferCodec.ChunkSize];
            for (int index = 0; index < totalChunks; index++)
            {
                int read = ReadChunk(input, buffer);
                var acknowledged = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
                transfer.ChunkAcknowledged = acknowledged;
                transfer.AwaitedChunkMessageId = await SendSimple(
                    MessageType.FILE_CHUNK,
                    FileTransferCodec.EncodeFileChunk(transfer.TransferId, index, buffer, read));

                if (await Task.WhenAny(acknowledged.Task, Task.Delay(ChunkAckTimeout)) != acknowledged.Task)
                {
                    throw new IOException($"Chunk {index} was never acknowledged");
                }

                transfer.BytesSent += read;
                AppendLog($"[FILE] chunk {index + 1}/{totalChunks} acknowledged");
                ShowTransferStatus(
                    $"Sending {transfer.FileName}",
                    Percentage(transfer.BytesSent, transfer.FileSize),
                    visible: true);
            }
        }

        await SendSimple(MessageType.FILE_END, transfer.TransferId);
        transfer.State = OutgoingFileTransfer.TransferState.WaitingForReceiverConfirmation;
        AppendLog("[FILE] all chunks acknowledged, waiting for the receiver to confirm the file");
        ShowTransferStatus($"{transfer.FileName}: waiting for the receiver to verify", 100, visible: true);

        var confirmation = transfer.ReceiverConfirmation.Task;
        if (await Task.WhenAny(confirmation, Task.Delay(FinalConfirmationTimeout)) != confirmation)
        {
            transfer.State = OutgoingFileTransfer.TransferState.Failed;
            AppendLog("[FILE] the receiver never confirmed the file");
            ShowTransferStatus($"Transfer failed: {transfer.FileName} was never confirmed");
            return;
        }

        var failure = await confirmation;
        if (failure == null)
        {
            transfer.State = OutgoingFileTransfer.TransferState.Completed;
            AppendLog("[FILE] transfer completed");
            ShowTransferStatus($"Transfer completed: {transfer.FileName}", 100, visible: true);
        }
        else
        {
            transfer.State = OutgoingFileTransfer.TransferState.Failed;
            AppendLog("[FILE] the receiver rejected the file: " + failure);
            ShowTransferStatus($"Transfer failed: {transfer.FileName} ({failure})");
        }
    }

    private async Task OnFileStart(Packet packet)
    {
        FileMetadata metadata;
        try
        {
            metadata = FileTransferCodec.DecodeFileStart(packet.Payload);
        }
        catch (InvalidDataException error)
        {
            AppendLog("[FILE] malformed FILE_START: " + error.Message);
            await SendFileFailed(new byte[FileTransferCodec.TransferIdSize], FileFailureReason.MALFORMED_START);
            return;
        }

        if (_incomingTransfer != null)
        {
            await SendFileFailed(metadata.TransferId, FileFailureReason.REJECTED);
            return;
        }

        var transfer = new IncomingFileTransfer(metadata, DownloadFolder);
        var openFailure = transfer.Open();
        if (openFailure != null)
        {
            AppendLog("[FILE] cannot create the destination file");
            await SendFileFailed(metadata.TransferId, openFailure.Value);
            ShowTransferStatus("Transfer failed: cannot save " + metadata.FileName);
            return;
        }

        _incomingTransfer = transfer;
        AppendLog($"[FILE] start transfer id={FileTransferCodec.ShortId(metadata.TransferId)} name={metadata.FileName} size={metadata.FileSize}");
        ShowTransferStatus($"Receiving {metadata.FileName} ({FormatSize(metadata.FileSize)})", 0, visible: true);
    }

    private async Task OnFileChunk(Packet packet)
    {
        var chunk = FileTransferCodec.DecodeFileChunk(packet.Payload);
        var transfer = _incomingTransfer;
        if (transfer == null || !FileTransferCodec.SameTransfer(transfer.Metadata.TransferId, chunk.TransferId))
        {
            await SendFileFailed(chunk.TransferId, FileFailureReason.UNKNOWN_TRANSFER);
            return;
        }

        var outcome = transfer.WriteChunk(chunk.ChunkIndex, chunk.Data, out var reason);
        switch (outcome)
        {
            case ChunkOutcome.Written:
                await SendAck(packet.MessageId);
                ShowTransferStatus(
                    $"Receiving {transfer.Metadata.FileName}",
                    Percentage(transfer.BytesWritten, transfer.Metadata.FileSize),
                    visible: true);
                break;
            case ChunkOutcome.Duplicate:
                AppendLog($"[FILE] chunk {chunk.ChunkIndex} already written, acknowledging again");
                await SendAck(packet.MessageId);
                break;
            default:
                AppendLog($"[FILE] chunk {chunk.ChunkIndex} rejected: {reason}");
                await SendFileFailed(transfer.Metadata.TransferId, reason);
                transfer.AbortAndDelete();
                _incomingTransfer = null;
                ShowTransferStatus("Transfer failed: " + transfer.Metadata.FileName);
                break;
        }
    }

    /// <summary>
    /// FILE_END only means the sender finished transmitting. The file is verified first and
    /// FILE_RECEIVED is sent afterwards, so the sender learns the file really arrived.
    /// </summary>
    private async Task OnFileEnd(Packet packet)
    {
        var transferId = FileTransferCodec.DecodeTransferId(packet.Payload);
        var transfer = _incomingTransfer;
        if (transfer == null || !FileTransferCodec.SameTransfer(transfer.Metadata.TransferId, transferId))
        {
            await SendFileFailed(transferId, FileFailureReason.UNKNOWN_TRANSFER);
            return;
        }

        AppendLog("[FILE] receiver verifying SHA-256");
        ShowTransferStatus("Verifying " + transfer.Metadata.FileName, 100, visible: true);
        var failure = await Task.Run(() => transfer.Verify());
        _incomingTransfer = null;

        if (failure == null)
        {
            _lastSavedFile = transfer.Destination;
            OpenFolderButton.IsEnabled = true;
            AppendLog("[FILE] FILE_RECEIVED");
            await SendSimple(MessageType.FILE_RECEIVED, transferId);
            ShowTransferStatus(
                $"Received successfully, SHA-256 verified: {Path.GetFileName(transfer.Destination)}",
                100,
                visible: true);
        }
        else
        {
            AppendLog("[FILE] verification failed: " + failure);
            await SendFileFailed(transferId, failure.Value);
            transfer.AbortAndDelete();
            ShowTransferStatus($"Transfer failed: {transfer.Metadata.FileName} ({failure})");
        }
    }

    private void OpenFolder_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            if (_lastSavedFile != null && File.Exists(_lastSavedFile))
            {
                Process.Start("explorer.exe", "/select,\"" + _lastSavedFile + "\"");
            }
            else
            {
                Directory.CreateDirectory(DownloadFolder);
                Process.Start("explorer.exe", DownloadFolder);
            }
        }
        catch (Exception error)
        {
            AppendLog("[FILE] cannot open the folder: " + error.Message);
        }
    }

    private Task SendFileFailed(byte[] transferId, FileFailureReason reason) =>
        SendSimple(MessageType.FILE_FAILED, FileTransferCodec.EncodeFileFailed(transferId, reason));

    private Task SendAck(long messageId) =>
        Dispatch(new Packet(ProtocolConstants.ProtocolVersion, MessageType.ACK, messageId, Array.Empty<byte>()));

    private void ClearTransfers()
    {
        _outgoingTransfer?.Cancel();
        _outgoingTransfer = null;
        _incomingTransfer?.AbortAndDelete();
        _incomingTransfer = null;
    }

    /// <summary>Fills the buffer so every chunk except the last one is exactly ChunkSize bytes.</summary>
    private static int ReadChunk(Stream input, byte[] buffer)
    {
        int offset = 0;
        while (offset < buffer.Length)
        {
            int read = input.Read(buffer, offset, buffer.Length - offset);
            if (read == 0) break;
            offset += read;
        }
        return offset;
    }

    private static int Percentage(long done, long total) =>
        total <= 0 ? 100 : (int)(done * 100 / total);

    private static string FormatSize(long bytes) => bytes switch
    {
        >= 1024 * 1024 => $"{bytes / (1024.0 * 1024.0):0.0} MB",
        >= 1024 => $"{bytes / 1024.0:0.0} KB",
        _ => $"{bytes} B"
    };

    private void ShowTransferStatus(string text, int percentage = -1, bool visible = false)
    {
        if (!Dispatcher.CheckAccess())
        {
            Dispatcher.Invoke(() => ShowTransferStatus(text, percentage, visible));
            return;
        }

        TransferStatusText.Text = text;
        TransferProgressBar.Visibility = visible ? Visibility.Visible : Visibility.Collapsed;
        if (percentage >= 0)
        {
            TransferProgressBar.Value = percentage;
        }
    }

    private void OnDisconnected()
    {
        _connected = false;
        _deliveredMessageIds.Clear();
        _deliveredMessageIdOrder.Clear();
        ClearTransfers();
        ClearSecurityState();
        SendButton.IsEnabled = false;
        SendFileButton.IsEnabled = false;
        SetConnection(_server.IsListening ? "Waiting" : "Disconnected");
        if (!_server.IsListening)
        {
            SetConnectedDevice("-");
        }
    }

    private void RefreshBluetoothStatus()
    {
        if (_server.RfcommAvailable || _server.IsListening)
        {
            BluetoothStatusText.Text = "Bluetooth: RFCOMM available";
            return;
        }

        BluetoothStatusText.Text = RfcommServer.RadioStatusLabel();
    }

    private void SetListener(string value) => ListenerStatusText.Text = "Listener: " + value;

    private void SetConnection(string value) => ConnectionStatusText.Text = "Connection: " + value;

    private void SetConnectedDevice(string name) => ConnectedDeviceText.Text = "Connected Device: " + name;

    private void AppendLog(string line)
    {
        if (!Dispatcher.CheckAccess())
        {
            Dispatcher.Invoke(() => AppendLog(line));
            return;
        }
        if (LogBox.Text.Length > 0)
        {
            LogBox.AppendText(Environment.NewLine);
        }
        LogBox.AppendText(line);
        LogBox.ScrollToEnd();
    }
}
