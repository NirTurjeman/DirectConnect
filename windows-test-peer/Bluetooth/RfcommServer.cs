using System.Net.Sockets;
using DirectConnect.WindowsTestPeer.Protocol;
using InTheHand.Net.Bluetooth;
using InTheHand.Net.Bluetooth.Sdp;
using InTheHand.Net.Sockets;

namespace DirectConnect.WindowsTestPeer.Bluetooth;

/// <summary>
/// Bluetooth Classic RFCOMM listener. Same role as Android listenUsingRfcommWithServiceRecord.
/// Uses 32feet.NET (InTheHand.Net.Bluetooth) over Winsock RFCOMM, not BLE or TCP.
/// </summary>
public sealed class RfcommServer : IDisposable
{
    private readonly SemaphoreSlim _writeLock = new(1, 1);
    private BluetoothListener? _listener;
    private BluetoothClient? _client;
    private NetworkStream? _stream;
    private CancellationTokenSource? _listenCts;
    private CancellationTokenSource? _readCts;
    private Task? _acceptTask;

    public event EventHandler<string>? Log;
    public event EventHandler<Packet>? PacketReceived;
    public event EventHandler<string>? DeviceConnected;
    public event EventHandler? Disconnected;
    public event EventHandler<string>? Failed;

    public bool IsListening { get; private set; }
    public bool IsConnected => _stream != null;
    public bool RfcommAvailable { get; private set; }

    /// <summary>
    /// Radio metadata is only a hint: on some machines it reports nothing even though
    /// RFCOMM works. It is logged for diagnostics and never used to block Start Listener.
    /// </summary>
    public static void LogRadioDiagnostics(Action<string> log)
    {
        try
        {
            var radio = BluetoothRadio.Default;
            log("[BT] BluetoothRadio.Default: " + (radio == null ? "null" : DescribeRadio(radio)));
        }
        catch (Exception error)
        {
            log("[BT] BluetoothRadio.Default: exception " + error.GetType().Name + ": " + error.Message);
        }
    }

    public static bool RadioDetectionAvailable()
    {
        try
        {
            return BluetoothRadio.Default != null;
        }
        catch
        {
            return false;
        }
    }

    public Task StartListenerAsync()
    {
        if (IsListening)
        {
            return Task.CompletedTask;
        }

        LogRadioDiagnostics(RaiseLog);

        try
        {
            RaiseLog("[BT] Creating BluetoothListener...");
            RaiseLog("[BT] Service UUID: " + ProtocolConstants.ServiceUuid.ToString("D"));
            RaiseLog("[BT] Service name: " + ProtocolConstants.ServiceName);
            _listener = new BluetoothListener(ProtocolConstants.ServiceUuid);
            _listener.ServiceName = ProtocolConstants.ServiceName;
            RaiseLog("[BT] Calling BluetoothListener.Start()...");
            _listener.Start();
            RaiseLog("[BT] BluetoothListener.Start() SUCCESS");
            RaiseLog("[BT] RFCOMM listener active");
            LogServiceRecord();
        }
        catch (Exception error)
        {
            RaiseLog("[BT] BluetoothListener.Start() FAILED");
            RaiseLog("[BT] Exception type: " + error.GetType().FullName);
            RaiseLog("[BT] Message: " + error.Message);
            RaiseLog("[BT] HResult: 0x" + error.HResult.ToString("X8"));
            RaiseLog("[BT] InnerException: " + (error.InnerException == null ? "null" : error.InnerException.GetType().FullName + ": " + error.InnerException.Message));
            _listener = null;
            throw;
        }

        IsListening = true;
        RfcommAvailable = true;
        _listenCts = new CancellationTokenSource();
        _acceptTask = Task.Run(() => AcceptLoop(_listenCts.Token));
        return Task.CompletedTask;
    }

    public static string RadioStatusLabel()
    {
        if (!RadioDetectionAvailable())
        {
            return "Bluetooth: Detection unavailable";
        }

        try
        {
            var radio = BluetoothRadio.Default;
            bool enabled = radio != null && radio.Mode != RadioMode.PowerOff;
            return enabled ? "Bluetooth: Enabled" : "Bluetooth: Disabled";
        }
        catch
        {
            return "Bluetooth: Detection unavailable";
        }
    }

    private static string DescribeRadio(BluetoothRadio radio)
    {
        try
        {
            return (radio.Name ?? "(unnamed)") + " mode=" + radio.Mode;
        }
        catch
        {
            return radio.ToString() ?? "unknown radio";
        }
    }

    public void StopListener()
    {
        IsListening = false;
        try
        {
            _listenCts?.Cancel();
            _listener?.Stop();
        }
        catch
        {
            // Stopping a blocking Accept is expected to throw.
        }
        _listener = null;
        RaiseLog("[BT] Listener stopped");
    }

    public async Task SendAsync(Packet packet)
    {
        var stream = _stream ?? throw new InvalidOperationException("Not connected");
        var bytes = PacketCodec.Encode(packet);
        await _writeLock.WaitAsync();
        try
        {
            await stream.WriteAsync(bytes);
            await stream.FlushAsync();
        }
        finally
        {
            _writeLock.Release();
        }
    }

    public Task DisconnectAsync()
    {
        CloseClient("Disconnected");
        return Task.CompletedTask;
    }

    public void Dispose()
    {
        StopListener();
        CloseClient(null);
        _writeLock.Dispose();
    }

    /// <summary>
    /// Diagnostics only: what Windows published for this listener. 32feet exposes a
    /// ServiceRecord only when one was handed to the constructor, so for a UUID-only
    /// listener this reports that the record (and with it the channel) is unavailable.
    /// </summary>
    private void LogServiceRecord()
    {
        ServiceRecord? record;
        try
        {
            record = _listener?.ServiceRecord;
        }
        catch (Exception error)
        {
            RaiseLog("[SDP] ServiceRecord threw " + error.GetType().FullName + ": " + error.Message);
            return;
        }

        if (record == null)
        {
            RaiseLog("[SDP] BluetoothListener.ServiceRecord is null; 32feet does not expose the generated record here.");
            RaiseLog("[SDP] RFCOMM channel: not readable from this API. Windows assigned one when Start() succeeded.");
            return;
        }

        RaiseLog("[SDP] ServiceRecord attributes: " + record.Count);
        foreach (var id in record.AttributeIds)
        {
            var attribute = record.GetAttributeById(id);
            RaiseLog($"[SDP]   0x{(ushort)id:X4} {id} type={attribute.Value.ElementType} value={attribute.Value.Value}");
        }

        try
        {
            RaiseLog("[SDP] RFCOMM channel: " + ServiceRecordHelper.GetRfcommChannelNumber(record));
        }
        catch (Exception error)
        {
            RaiseLog("[SDP] RFCOMM channel unavailable: " + error.GetType().Name + ": " + error.Message);
        }

        try
        {
            RaiseLog("[SDP] raw record: " + BitConverter.ToString(record.ToByteArray()));
        }
        catch (Exception error)
        {
            RaiseLog("[SDP] raw record unavailable: " + error.GetType().Name + ": " + error.Message);
        }
    }

    private void AcceptLoop(CancellationToken token)
    {
        while (!token.IsCancellationRequested && _listener != null)
        {
            BluetoothClient incoming;
            try
            {
                RaiseLog("[BT] AcceptBluetoothClient() waiting for an incoming RFCOMM connection...");
                incoming = _listener.AcceptBluetoothClient();
                RaiseLog("[BT] AcceptBluetoothClient() returned a client");
            }
            catch (Exception) when (token.IsCancellationRequested || !IsListening)
            {
                break;
            }
            catch (Exception error)
            {
                if (IsListening)
                {
                    IsListening = false;
                    Failed?.Invoke(this, error.Message);
                }
                break;
            }

            if (_client != null)
            {
                RaiseLog("[BT] Already connected, closing extra socket");
                incoming.Dispose();
                continue;
            }

            Attach(incoming);
        }
    }

    private void Attach(BluetoothClient incoming)
    {
        _client = incoming;
        _stream = incoming.GetStream();
        string name = string.IsNullOrWhiteSpace(incoming.RemoteMachineName)
            ? "Android device"
            : incoming.RemoteMachineName;
        RaiseLog("[BT] Device connected name=" + name + " endpoint=" + DescribeRemoteEndPoint(incoming));
        DeviceConnected?.Invoke(this, name);

        _readCts = new CancellationTokenSource();
        _ = Task.Run(() => ReadLoop(_readCts.Token));
    }

    private async Task ReadLoop(CancellationToken token)
    {
        var stream = _stream;
        if (stream == null)
        {
            return;
        }

        try
        {
            while (!token.IsCancellationRequested)
            {
                var packet = await PacketCodec.ReadPacketAsync(stream, token);
                if (packet == null)
                {
                    break;
                }
                PacketReceived?.Invoke(this, packet);
            }
        }
        catch (OperationCanceledException)
        {
        }
        catch (Exception error)
        {
            if (!token.IsCancellationRequested)
            {
                Failed?.Invoke(this, error.Message);
            }
        }
        finally
        {
            CloseClient("Remote closed");
        }
    }

    private void CloseClient(string? reason)
    {
        bool hadClient = _client != null || _stream != null;
        _readCts?.Cancel();
        _readCts?.Dispose();
        _readCts = null;
        try { _stream?.Dispose(); } catch { }
        try { _client?.Dispose(); } catch { }
        _stream = null;
        _client = null;
        if (hadClient && reason != null)
        {
            RaiseLog("[BT] Disconnected");
            Disconnected?.Invoke(this, EventArgs.Empty);
        }
    }

    private static string DescribeRemoteEndPoint(BluetoothClient client)
    {
        try
        {
            return client.Client?.RemoteEndPoint?.ToString() ?? "(unknown)";
        }
        catch (Exception error)
        {
            return "(unreadable: " + error.GetType().Name + ")";
        }
    }

    private void RaiseLog(string line) => Log?.Invoke(this, line);
}
