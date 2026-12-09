using System.ComponentModel;
using System.Globalization;
using System.Runtime.CompilerServices;
using Avalonia.Media;
using Avalonia.Threading;
using RawCam.Core.Protocol;
using RawCam.Core.Session;
using RawCam.Media;

namespace RawCam.App;

/// <summary>
/// Presentation state for the main window. Owns the host session, the decoder and
/// the frame path; the view only binds and draws.
/// </summary>
public sealed class MainWindowViewModel : INotifyPropertyChanged, IDisposable
{
    private static readonly IBrush StatusIdle = Brushes.Gold;
    private static readonly IBrush StatusLive = Brush.Parse("#5FB37A");

    private readonly HostSession _session;
    private readonly RawCam.Core.Security.TlsIdentity? _tls;
    private readonly VirtualCameraFeeder _feeder = new();
    private H264Decoder? _decoder;
    private VideoView? _view;
    private int _streamFps = 30;

    private long _frames;
    private long _bytes;
    private long _decodeNanos;
    private long _decodeCalls;
    private long _windowStartTicks;
    private long _windowFrames;
    private long _windowBytes;

    private string _statusText = "Starting…";
    private string _statusDetail = "";
    private string _portText = "7420";
    private string _peerName = "No camera connected";
    private string _sessionId = "";
    private string _fpsText = "—";
    private string _bitrateText = "—";
    private string _latencyText = "—";
    private string _rttText = "—";
    private string _droppedText = "—";
    private string _decodeText = "—";
    private string _resolutionText = "—";
    private string _framesText = "0";
    private bool _isLive;
    private IBrush _statusBrush = StatusIdle;

    private double _zoom = 1.0;
    private double _exposure;
    private int _resolutionIndex = 0;
    private int _fpsIndex = 1;

    private bool _virtualCameraInstalled;
    private string _virtualCameraLabel = "ENABLE VIRTUAL CAMERA";
    private string? _virtualCameraHint;
    private string _encryptionDetail = "TLS1.3";

    private string? _snapshotPath;
    private int _snapshotAfterFrames = 90;
    private int _framesSinceSnapshotRequested;

    public MainWindowViewModel()
    {
        // Created here rather than inside HostSession so the fingerprint can be
        // shown: the phone pins it, so the user has to be able to read it.
        try
        {
            _tls = RawCam.Core.Security.TlsIdentity.LoadOrCreate();
            _encryptionDetail = $"TLS1.3 · {_tls.FingerprintGrouped}";
        }
        catch (Exception ex)
        {
            _encryptionDetail = $"TLS unavailable: {ex.Message}";
        }

        _session = new HostSession(new HostSessionOptions
        {
            Port = 7420,
            TlsIdentity = _tls,
        });

        _session.OnNotice += notice =>
            Dispatcher.UIThread.Post(() =>
            {
                StatusDetail = notice.Message;
                if (notice.Level is "warn" or "error")
                    StatusText = notice.Message;
            });

        _session.OnPeerConnected += peer =>
            Dispatcher.UIThread.Post(() =>
            {
                PeerName = peer.DeviceName;
                SessionId = peer.SessionId[..Math.Min(8, peer.SessionId.Length)];
                IsLive = true;
                StatusText = "Connected";
                StatusBrush = StatusLive;
            });

        _session.OnPeerDisconnected += _ =>
            Dispatcher.UIThread.Post(() =>
            {
                PeerName = "No camera connected";
                SessionId = "";
                IsLive = false;
                StatusText = "Waiting for a phone";
                StatusBrush = StatusIdle;
                _feeder.MarkIdle();
                ResetDecoder();
            });

        _session.OnStreamConfig += (_, config) =>
        {
            Dispatcher.UIThread.Post(() =>
            {
                ResolutionText = $"{config.Width}×{config.Height} · {config.Fps:0.#} fps · {config.Codec}";
            });
            _streamFps = config.Fps > 0 ? (int)Math.Round(config.Fps) : 30;
            ResetDecoder();
            _decoder = new H264Decoder(
                config.Codec == CodecId.Hevc
                    ? FFmpeg.AutoGen.AVCodecID.AV_CODEC_ID_HEVC
                    : FFmpeg.AutoGen.AVCodecID.AV_CODEC_ID_H264);
        };

        _session.OnVideoFrame += (_, frame) => HandleFrame(frame);
    }

    // ------------------------------------------------------------- binding

    public event PropertyChangedEventHandler? PropertyChanged;

    /// <summary>Raised on the UI thread after the preview snapshot was written.</summary>
    public event Action<string>? SnapshotSaved;

    public string StatusText { get => _statusText; set => Set(ref _statusText, value); }
    public string StatusDetail { get => _statusDetail; set => Set(ref _statusDetail, value); }
    public string PortText { get => _portText; set => Set(ref _portText, value); }
    public string PeerName { get => _peerName; set => Set(ref _peerName, value); }
    public string SessionId { get => _sessionId; set => Set(ref _sessionId, value); }
    public string FpsText { get => _fpsText; set => Set(ref _fpsText, value); }
    public string BitrateText { get => _bitrateText; set => Set(ref _bitrateText, value); }
    public string LatencyText { get => _latencyText; set => Set(ref _latencyText, value); }
    public string RttText { get => _rttText; set => Set(ref _rttText, value); }
    public string DroppedText { get => _droppedText; set => Set(ref _droppedText, value); }
    public string DecodeText { get => _decodeText; set => Set(ref _decodeText, value); }
    public string ResolutionText { get => _resolutionText; set => Set(ref _resolutionText, value); }
    public string FramesText { get => _framesText; set => Set(ref _framesText, value); }
    public bool IsLive { get => _isLive; set => Set(ref _isLive, value); }
    public IBrush StatusBrush { get => _statusBrush; set => Set(ref _statusBrush, value); }

    public string VirtualCameraLabel
    {
        get => _virtualCameraLabel;
        private set => Set(ref _virtualCameraLabel, value);
    }

    /// <summary>Shown under the button when installation is unavailable or failed.</summary>
    public string? VirtualCameraHint
    {
        get => _virtualCameraHint;
        private set
        {
            if (!Set(ref _virtualCameraHint, value)) return;
            PropertyChanged?.Invoke(
                this, new System.ComponentModel.PropertyChangedEventArgs(nameof(HasVirtualCameraHint)));
        }
    }

    public bool HasVirtualCameraHint => !string.IsNullOrEmpty(_virtualCameraHint);

    /// <summary>
    /// How the connection is protected, including the certificate fingerprint the
    /// phone pins. Shown so two people can compare it without a QR code.
    /// </summary>
    public string EncryptionDetail
    {
        get => _encryptionDetail;
        private set => Set(ref _encryptionDetail, value);
    }

    public bool VirtualCameraInstalled
    {
        get => _virtualCameraInstalled;
        private set
        {
            if (!Set(ref _virtualCameraInstalled, value)) return;
            VirtualCameraLabel = value ? "DISABLE VIRTUAL CAMERA" : "ENABLE VIRTUAL CAMERA";
        }
    }

    public double Zoom
    {
        get => _zoom;
        set
        {
            if (Set(ref _zoom, value)) SendCameraParam("zoom", Math.Round(value, 2));
        }
    }

    public double Exposure
    {
        get => _exposure;
        set
        {
            if (Set(ref _exposure, value)) SendCameraParam("exposureEv", Math.Round(value, 1));
        }
    }

    public int ResolutionIndex
    {
        get => _resolutionIndex;
        set
        {
            // ComboBox reports -1 before it has a selection; acting on that would
            // restart the stream on the first layout pass.
            if (value < 0 || !Set(ref _resolutionIndex, value)) return;
            var (w, h) = value switch
            {
                1 => (1920, 1080),
                2 => (3840, 2160),
                _ => (1280, 720),
            };
            var parameters = new System.Text.Json.Nodes.JsonObject { ["width"] = w, ["height"] = h };
            SendToCamera("set", "stream", parameters);
        }
    }

    public int FpsIndex
    {
        get => _fpsIndex;
        set
        {
            if (value < 0 || !Set(ref _fpsIndex, value)) return;
            var fps = value switch
            {
                0 => 24,
                2 => 60,
                _ => 30,
            };
            var parameters = new System.Text.Json.Nodes.JsonObject { ["fps"] = fps };
            SendToCamera("set", "stream", parameters);
        }
    }

    // ------------------------------------------------------------ lifecycle

    public void AttachView(VideoView view) => _view = view;

    /// <summary>
    /// Saves the rendered preview to <paramref name="path"/> once the stream has
    /// been running for <paramref name="afterFrames"/> frames.
    /// </summary>
    public void RequestSnapshot(string path, int afterFrames = 90)
    {
        _snapshotPath = path;
        _snapshotAfterFrames = afterFrames;
        _framesSinceSnapshotRequested = 0;
    }

    public async Task StartAsync()
    {
        try
        {
            await _session.StartAsync().ConfigureAwait(true);
            StatusText = "Waiting for a phone";
            StatusDetail = $"listening on {PortText} — run: adb reverse tcp:{PortText} tcp:{PortText}";
        }
        catch (Exception ex)
        {
            StatusText = $"Could not listen: {ex.Message}";
        }
    }

    public void SwitchCamera() => SendToCamera("switch", null, null, "cameraId");

    /// <summary>
    /// Installs or removes the DirectShow filter so the phone appears as a normal
    /// webcam in OBS, Zoom, Discord and Chrome.
    /// </summary>
    public void ToggleVirtualCamera()
    {
        if (!VirtualCameraInstaller.DllExists)
        {
            VirtualCameraHint = "RawCamVirtualCamera.dll is missing from this folder";
            return;
        }

        string error;
        var ok = VirtualCameraInstalled
            ? VirtualCameraInstaller.Uninstall(out error)
            : VirtualCameraInstaller.Install(out error);

        RefreshVirtualCameraState();

        StatusDetail = ok
            ? (VirtualCameraInstalled
                ? "virtual camera installed — select \"RawCam Virtual Camera\" in any app"
                : "virtual camera removed")
            : $"virtual camera: {error}";
        VirtualCameraHint = ok ? null : error;
    }

    public void RefreshVirtualCameraState() =>
        VirtualCameraInstalled = VirtualCameraInstaller.IsInstalled;

    // --------------------------------------------------------------- frames

    private void HandleFrame(in VideoFrameView frame)
    {
        Interlocked.Increment(ref _frames);
        Interlocked.Add(ref _bytes, frame.AnnexB.Length);

        var nowTicks = Environment.TickCount64;
        if (_windowStartTicks == 0)
        {
            _windowStartTicks = nowTicks;
        }
        else if (nowTicks - _windowStartTicks >= 1000)
        {
            var elapsed = nowTicks - _windowStartTicks;
            var fps = (Interlocked.Read(ref _frames) - _windowFrames) * 1000.0 / elapsed;
            var kbps = (Interlocked.Read(ref _bytes) - _windowBytes) * 8.0 / elapsed;
            var decodeMs = _decodeCalls > 0 ? _decodeNanos / _decodeCalls / 1_000_000.0 : 0;
            var peer = _session.Peers.FirstOrDefault();

            _windowStartTicks = nowTicks;
            _windowFrames = Interlocked.Read(ref _frames);
            _windowBytes = Interlocked.Read(ref _bytes);

            Dispatcher.UIThread.Post(() =>
            {
                FpsText = fps.ToString("0.0", CultureInfo.InvariantCulture);
                BitrateText = $"{kbps / 1000:0.0} Mbps";
                DecodeText = $"{decodeMs:0.00} ms";
                FramesText = Interlocked.Read(ref _frames).ToString("N0");
                if (peer is not null)
                {
                    RttText = $"{peer.RttMs:0} ms";
                    DroppedText = peer.DroppedFrames.ToString("N0");
                }
            });
        }

        var decoder = _decoder;
        if (decoder is null) return;

        var offset = _session.Peers.FirstOrDefault()?.CameraToHostOffsetUs ?? double.NaN;
        if (!double.IsNaN(offset))
        {
            var latency = (Environment.TickCount64 * 1000L - (frame.PtsUs + offset)) / 1000.0;
            Dispatcher.UIThread.Post(() =>
                LatencyText = string.Create(CultureInfo.InvariantCulture, $"{latency:0.0} ms"));
        }

        var stopwatch = System.Diagnostics.Stopwatch.StartNew();
        try
        {
            decoder.Decode(frame.AnnexB, frame.PtsUs, decoded =>
            {
                _view?.Present(decoded.Width, decoded.Height, decoded.DataPtr, decoded.Stride);

                // The virtual camera consumes the same BGRA the preview draws, so
                // the phone's picture reaches every webcam-capable app unchanged.
                _feeder.Publish(decoded.DataPtr, decoded.Stride, decoded.Width, decoded.Height, _streamFps);

                var path = _snapshotPath;
                if (path is not null &&
                    Interlocked.Increment(ref _framesSinceSnapshotRequested) >= _snapshotAfterFrames)
                {
                    _snapshotPath = null;
                    Dispatcher.UIThread.Post(() =>
                    {
                        var saved = _view is not null && _view.SaveSnapshot(path);
                        StatusDetail = saved ? $"snapshot written: {path}" : "snapshot failed: nothing rendered yet";
                        if (saved) SnapshotSaved?.Invoke(path);
                    });
                }
            });
        }
        catch (Exception)
        {
            // A decode failure must not tear down the media loop — drop the frame
            // and let the next keyframe resynchronise the decoder.
            ResetDecoder();
            return;
        }
        stopwatch.Stop();

        Interlocked.Add(ref _decodeNanos,
            stopwatch.ElapsedTicks * 1_000_000_000L / System.Diagnostics.Stopwatch.Frequency);
        Interlocked.Increment(ref _decodeCalls);
    }

    private void ResetDecoder()
    {
        var previous = Interlocked.Exchange(ref _decoder, null);
        previous?.Dispose();
    }

    // -------------------------------------------------------------- helpers

    private CameraPeer? Peer => _session.Peers.FirstOrDefault();

    private double? _pendingCameraValue;
    private string? _pendingCameraKey;
    private bool _cameraFlushScheduled;
    private readonly object _cameraFlushGate = new();

    private void SendCameraParam(string key, double value)
    {
        // A slider raises ValueChanged on every pixel of travel; sending a control
        // message each time would be dozens of messages per second for a value that
        // has not settled. Coalesce them: at most one message per 120 ms, always
        // followed by a final one so the last value the user chose is the one that
        // arrives.
        lock (_cameraFlushGate)
        {
            _pendingCameraKey = key;
            _pendingCameraValue = value;
            if (_cameraFlushScheduled) return;
            _cameraFlushScheduled = true;
        }

        _ = FlushCameraParamAsync();
    }

    private async Task FlushCameraParamAsync()
    {
        while (true)
        {
            await Task.Delay(120).ConfigureAwait(false);

            string? key;
            double value;
            lock (_cameraFlushGate)
            {
                key = _pendingCameraKey;
                value = _pendingCameraValue ?? 0;
                _pendingCameraKey = null;
                _pendingCameraValue = null;
                if (key is null)
                {
                    // Nothing left: stop and let the next change start a new flush.
                    _cameraFlushScheduled = false;
                    return;
                }
            }

            SendToCamera("set", "camera",
                new System.Text.Json.Nodes.JsonObject { [key] = value });
        }
    }

    private void SendToCamera(string op, string? target, System.Text.Json.Nodes.JsonObject? parameters,
        string? cameraId = null)
    {
        var peer = Peer;
        if (peer is null) return;

        if (cameraId is not null)
        {
            parameters = new System.Text.Json.Nodes.JsonObject { ["cameraId"] = cameraId };
            op = "switch";
            target = null;
        }

        _ = Task.Run(async () =>
        {
            try
            {
                await peer.RequestAsync(op, target, parameters).ConfigureAwait(false);
            }
            catch
            {
                // A rejected control change is surfaced by the notice handler; a
                // failed slider drag must never take the stream down.
            }
        });
    }

    private bool Set<T>(ref T field, T value, [CallerMemberName] string? name = null)
    {
        if (EqualityComparer<T>.Default.Equals(field, value)) return false;
        field = value;
        PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(name));
        return true;
    }

    public void Dispose()
    {
        ResetDecoder();
        _feeder.Dispose();
        _session.DisposeAsync().AsTask().GetAwaiter().GetResult();
        _tls?.Dispose();
    }
}
