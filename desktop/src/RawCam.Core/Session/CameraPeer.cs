using System.Net.Sockets;
using System.Text;
using System.Text.Json.Nodes;
using RawCam.Core.Protocol;

namespace RawCam.Core.Session;

/// <summary>
/// A decoded view over a <c>VIDEO_FRAME</c> payload. The underlying buffer belongs to
/// the pool and is recycled as soon as the callback returns — copy anything you keep.
/// </summary>
public readonly struct VideoFrameView
{
    public VideoFrameView(
        VideoFrameKind kind, CodecId codec, uint sequence, long ptsUs,
        uint durationUs, ushort width, ushort height, ReadOnlyMemory<byte> annexB)
    {
        Kind = kind;
        Codec = codec;
        Sequence = sequence;
        PtsUs = ptsUs;
        DurationUs = durationUs;
        Width = width;
        Height = height;
        AnnexB = annexB;
    }

    public VideoFrameKind Kind { get; }
    public CodecId Codec { get; }
    public uint Sequence { get; }
    public long PtsUs { get; }
    public uint DurationUs { get; }
    public ushort Width { get; }
    public ushort Height { get; }
    public ReadOnlyMemory<byte> AnnexB { get; }
    public bool IsKey => Kind == VideoFrameKind.Key;
}

public readonly struct StreamConfigView
{
    public StreamConfigView(
        CodecId codec, byte profile, ushort width, ushort height,
        ushort fpsNum, ushort fpsDen, uint bitrate, byte rotation,
        byte colorRange, ushort colorSpace, ReadOnlyMemory<byte> csd)
    {
        Codec = codec;
        Profile = profile;
        Width = width;
        Height = height;
        FpsNum = fpsNum;
        FpsDen = fpsDen;
        Bitrate = bitrate;
        Rotation = rotation;
        ColorRange = colorRange;
        ColorSpace = colorSpace;
        Csd = csd;
    }

    public CodecId Codec { get; }
    public byte Profile { get; }
    public ushort Width { get; }
    public ushort Height { get; }
    public ushort FpsNum { get; }
    public ushort FpsDen { get; }
    public uint Bitrate { get; }
    public byte Rotation { get; }
    public byte ColorRange { get; }
    public ushort ColorSpace { get; }
    public ReadOnlyMemory<byte> Csd { get; }
    public double Fps => FpsDen == 0 ? 0 : (double)FpsNum / FpsDen;
}

/// <summary>One connected phone: its control channel, its media channel, its clock.</summary>
public sealed class CameraPeer : IDisposable
{
    private readonly HostSession _session;
    private readonly TcpClient _controlClient;
    private readonly FrameWriter _controlWriter;
    private readonly object _sendGate = new();

    private TcpClient? _mediaClient;
    private FrameReader? _mediaReader;
    private CancellationTokenSource? _mediaCts;
    private Task? _mediaTask;

    private long _lastPingSentMono;
    private int _nextRequestId = 1;
    private readonly Dictionary<int, TaskCompletionSource<JsonObject>> _pending = new();
    private readonly object _pendingGate = new();

    /// <summary>
    /// Recent clock samples. We keep the one with the smallest RTT rather than the
    /// newest: the shortest round trip has the least queueing delay in it, so its
    /// offset is the closest to the truth. Without this the reported latency drifts
    /// by the width of the RTT and can read negative.
    /// </summary>
    private readonly Queue<(long RttUs, double OffsetUs)> _clockSamples = new();
    private readonly object _clockGate = new();
    private const int MaxClockSamples = 32;

    internal CameraPeer(
        string sessionId,
        string deviceName,
        TcpClient controlClient,
        System.IO.Stream controlStream,
        FrameWriter controlWriter,
        HostSession session)
    {
        SessionId = sessionId;
        DeviceName = deviceName;
        _controlClient = controlClient;
        _controlWriter = controlWriter;
        _session = session;
        _ = controlStream;
    }

    public string SessionId { get; }
    public string DeviceName { get; }

    /// <summary>Round-trip time to the phone, in milliseconds.</summary>
    public double RttMs { get; private set; }

    /// <summary>
    /// <c>hostMonoUs = cameraMonoUs + CameraToHostOffsetUs</c>, estimated from a
    /// NTP-style three-timestamp exchange. NaN until the first reply lands.
    /// </summary>
    public double CameraToHostOffsetUs { get; private set; } = double.NaN;

    public long FramesReceived { get; private set; }
    public long BytesReceived { get; private set; }
    public long LastSequence { get; private set; }
    public long DroppedFrames { get; private set; }

    public JsonObject Telemetry { get; private set; } = new();

    // ============================================================ control

    internal async Task RunControlLoopAsync(FrameReader reader, CancellationToken token)
    {
        _ = Task.Run(() => ClockPingLoopAsync(token), token);

        try
        {
            while (!token.IsCancellationRequested)
            {
                var frame = await reader.ReadAsync(token).ConfigureAwait(false);
                using (frame)
                {
                    switch (frame.Type)
                    {
                        case FrameType.Ping:
                            await ReplyToPingAsync(frame.Payload, token).ConfigureAwait(false);
                            break;

                        case FrameType.Pong:
                            OnPong(frame.Payload);
                            break;

                        case FrameType.Event:
                            HandleEvent(frame.Payload);
                            break;

                        case FrameType.Control:
                            HandleControl(frame.Payload);
                            break;

                        case FrameType.Goodbye:
                            return;

                        case FrameType.Error:
                            var err = JsonNode.Parse(frame.Payload.Span) as JsonObject;
                            _session.Notice("warn",
                                $"{DeviceName}: {err?["code"]} {err?["message"]}");
                            break;
                    }
                }
            }
        }
        catch (OperationCanceledException)
        {
        }
        catch (EndOfStreamException)
        {
        }
        catch (IOException ex)
        {
            _session.Notice("debug", $"{DeviceName}: {ex.Message}");
        }
    }

    private async Task ReplyToPingAsync(ReadOnlyMemory<byte> payload, CancellationToken token)
    {
        if (payload.Length < 8) return;
        var buffer = new byte[16];
        payload.Span[..8].CopyTo(buffer);
        System.Buffers.Binary.BinaryPrimitives.WriteInt64BigEndian(
            buffer.AsSpan(8), Environment.TickCount64 * 1000);
        await _controlWriter.WriteAsync(FrameType.Pong, buffer, cancellationToken: token)
            .ConfigureAwait(false);
    }

    private void OnPong(ReadOnlyMemory<byte> payload)
    {
        if (payload.Length < 16) return;
        var span = payload.Span;
        var echoed = System.Buffers.Binary.BinaryPrimitives.ReadInt64BigEndian(span);
        var responderMono = System.Buffers.Binary.BinaryPrimitives.ReadInt64BigEndian(span[8..]);

        if (echoed != _lastPingSentMono) return;   // stale reply from an earlier ping

        var receivedMono = Environment.TickCount64 * 1000L;
        var rttUs = receivedMono - echoed;
        var offsetUs = (echoed + receivedMono) / 2.0 - responderMono;

        lock (_clockGate)
        {
            _clockSamples.Enqueue((rttUs, offsetUs));
            while (_clockSamples.Count > MaxClockSamples) _clockSamples.Dequeue();

            var best = _clockSamples.Min(s => s.RttUs);
            foreach (var sample in _clockSamples)
            {
                if (sample.RttUs != best) continue;
                CameraToHostOffsetUs = sample.OffsetUs;
                break;
            }
        }

        RttMs = rttUs / 1000.0;
    }

    private async Task ClockPingLoopAsync(CancellationToken token)
    {
        while (!token.IsCancellationRequested)
        {
            try
            {
                await Task.Delay(TimeSpan.FromSeconds(2), token).ConfigureAwait(false);
                var payload = new byte[8];
                _lastPingSentMono = Environment.TickCount64 * 1000L;
                System.Buffers.Binary.BinaryPrimitives.WriteInt64BigEndian(payload, _lastPingSentMono);
                await _controlWriter.WriteAsync(FrameType.Ping, payload, cancellationToken: token)
                    .ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (Exception)
            {
                break;
            }
        }
    }

    private void HandleEvent(ReadOnlyMemory<byte> payload)
    {
        if (JsonNode.Parse(payload.Span) is JsonObject json) Telemetry = json;
    }

    private void HandleControl(ReadOnlyMemory<byte> payload)
    {
        if (JsonNode.Parse(payload.Span) is not JsonObject json) return;
        if (!json.TryGetPropertyValue("id", out var idNode) ||
            idNode is not JsonValue idValue || !idValue.TryGetValue<int>(out var id))
        {
            return;
        }

        TaskCompletionSource<JsonObject>? tcs;
        lock (_pendingGate) _pending.Remove(id, out tcs);
        tcs?.TrySetResult(json);
    }

    /// <summary>Sends a request and awaits its correlated response.</summary>
    public async Task<JsonObject> RequestAsync(
        string op,
        string? target = null,
        JsonObject? parameters = null,
        TimeSpan? timeout = null,
        CancellationToken cancellationToken = default)
    {
        var id = Interlocked.Increment(ref _nextRequestId) - 1;
        var json = new JsonObject { ["id"] = id, ["op"] = op };
        if (target is not null) json["target"] = target;
        if (parameters is not null) json["params"] = parameters;

        var tcs = new TaskCompletionSource<JsonObject>(TaskCreationOptions.RunContinuationsAsynchronously);
        lock (_pendingGate) _pending[id] = tcs;

        using var cancellation = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        cancellation.CancelAfter(timeout ?? TimeSpan.FromSeconds(5));
        await using var reg = cancellation.Token.Register(
            () => tcs.TrySetException(new TimeoutException($"{op} timed out")));

        await SendControlAsync(json, cancellationToken).ConfigureAwait(false);
        return await tcs.Task.ConfigureAwait(false);
    }

    public Task SendControlAsync(JsonObject json, CancellationToken cancellationToken = default)
    {
        lock (_sendGate)
        {
            return _controlWriter
                .WriteAsync(FrameType.Control, Encoding.UTF8.GetBytes(json.ToJsonString()),
                    cancellationToken: cancellationToken)
                .AsTask();
        }
    }

    /// <summary>Asks the camera for an immediate IDR so a join or loss recovers fast.</summary>
    public Task RequestKeyframeAsync(CancellationToken cancellationToken = default)
    {
        var json = new JsonObject { ["op"] = "requestKeyframe" };
        lock (_sendGate)
        {
            return _controlWriter
                .WriteAsync(FrameType.VideoCommand, Encoding.UTF8.GetBytes(json.ToJsonString()),
                    cancellationToken: cancellationToken)
                .AsTask();
        }
    }

    // ============================================================= media

    internal void AttachMedia(TcpClient client, FrameReader reader)
    {
        var previous = Interlocked.Exchange(ref _mediaClient, client);
        previous?.Dispose();

        _mediaReader = reader;
        _mediaCts = new CancellationTokenSource();
        _mediaTask = Task.Run(() => MediaLoopAsync(reader, _mediaCts.Token), _mediaCts.Token);
    }

    private async Task MediaLoopAsync(FrameReader reader, CancellationToken token)
    {
        try
        {
            while (!token.IsCancellationRequested)
            {
                var frame = await reader.ReadAsync(token).ConfigureAwait(false);
                using (frame)
                {
                    switch (frame.Type)
                    {
                        case FrameType.StreamConfig:
                            var config = ParseStreamConfig(frame.Payload);
                            if (config is { } cfg) _session.RaiseStreamConfig(this, cfg);
                            break;

                        case FrameType.VideoFrame:
                            var view = ParseVideoFrame(frame.Payload);
                            if (view is { } v)
                            {
                                FramesReceived++;
                                BytesReceived += frame.Payload.Length;
                                if (LastSequence != 0)
                                {
                                    // Unsigned arithmetic so a forward gap is a small
                                    // positive number; a duplicate or a reorder wraps to
                                    // something huge and is ignored rather than counted
                                    // as millions of lost frames.
                                    var expected = unchecked((uint)(LastSequence + 1));
                                    var ahead = unchecked(v.Sequence - expected);
                                    if (ahead > 0 && ahead < 1_000_000)
                                        DroppedFrames += ahead;
                                }
                                LastSequence = v.Sequence;
                                _session.RaiseVideoFrame(this, v);
                            }
                            break;
                    }
                }
            }
        }
        catch (OperationCanceledException)
        {
        }
        catch (EndOfStreamException)
        {
            _session.Notice("debug", $"{DeviceName}: media channel closed");
        }
        catch (IOException ex)
        {
            _session.Notice("debug", $"{DeviceName}: {ex.Message}");
        }
        catch (Exception ex)
        {
            // A faulted fire-and-forget task is invisible otherwise — this is the
            // one place a decode or parse bug must not disappear.
            _session.Notice("error", $"{DeviceName}: media loop failed: {ex.GetType().Name}: {ex.Message}");
        }
    }

    internal static VideoFrameView? ParseVideoFrame(ReadOnlyMemory<byte> payload)
    {
        var span = payload.Span;
        if (span.Length < VideoFrameHeader.Size) return null;

        var header = VideoFrameHeader.Parse(span);
        var annexB = payload[VideoFrameHeader.Size..];
        return new VideoFrameView(
            header.Kind, header.Codec, header.Sequence, header.PtsUs,
            header.DurationUs, header.Width, header.Height, annexB);
    }

    internal static StreamConfigView? ParseStreamConfig(ReadOnlyMemory<byte> payload)
    {
        var span = payload.Span;
        if (span.Length < StreamConfigHeader.Size) return null;

        var header = StreamConfigHeader.Parse(span);
        var csd = payload.Slice(StreamConfigHeader.Size, (int)header.CsdLength);
        return new StreamConfigView(
            header.Codec, header.Profile, header.Width, header.Height,
            header.FpsNum, header.FpsDen, header.Bitrate, header.Rotation,
            header.ColorRange, header.ColorSpace, csd);
    }

    public void Dispose()
    {
        _mediaCts?.Cancel();
        try { _mediaClient?.Dispose(); } catch { /* already gone */ }
        try { _controlClient.Dispose(); } catch { /* already gone */ }
        lock (_pendingGate)
        {
            foreach (var tcs in _pending.Values) tcs.TrySetCanceled();
            _pending.Clear();
        }
    }
}
