using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.Json.Nodes;
using RawCam.Core.Protocol;
using RawCam.Core.Session;
using Xunit;

namespace RawCam.Core.Tests;

/// <summary>
/// Drives a real <see cref="HostSession"/> over loopback with a scripted camera,
/// so the handshake, the two-channel model and the media path are exercised the
/// same way the phone exercises them.
/// </summary>
public sealed class SessionTests : IAsyncLifetime
{
    private HostSession _session = null!;
    private int _port;

    public async Task InitializeAsync()
    {
        // Framing tests drive the protocol directly, so they opt out of TLS;
        // the handshake itself is covered end to end by the running application.
        _session = new HostSession(new HostSessionOptions { Port = 0, EnableTls = false });
        await _session.StartAsync();
        _port = _session.Port;
        Assert.NotEqual(0, _port);
    }

    public async Task DisposeAsync()
    {
        await _session.DisposeAsync();
    }

    // ------------------------------------------------------------ transport

    private TcpClient Connect()
    {
        var client = new TcpClient();
        client.Connect(IPAddress.Loopback, _port);
        client.NoDelay = true;
        return client;
    }

    private static FrameReader Reader(TcpClient c) => new(c.GetStream());
    private static FrameWriter Writer(TcpClient c) => new(c.GetStream());

    private static async Task<JsonObject> ExpectJsonAsync(FrameReader reader, FrameType type)
    {
        using var frame = await reader.ReadAsync().AsTask().WaitAsync(TimeSpan.FromSeconds(5));
        Assert.Equal(type, frame.Type);
        var json = JsonNode.Parse(frame.Payload.Span)?.AsObject();
        Assert.NotNull(json);
        return json!;
    }

    private static JsonObject Hello() => new()
    {
        ["v"] = HostSession.ProtocolVersion,
        ["role"] = Role.Camera,
        ["device"] = new JsonObject { ["name"] = "Test Camera", ["model"] = "unit-test" },
        ["nonce"] = Convert.ToBase64String(Enumerable.Range(0, 16).Select(i => (byte)i).ToArray()),
    };

    /// <summary>Runs the control handshake and returns the session id.</summary>
    private async Task<string> HandshakeAsync(TcpClient control)
    {
        var writer = Writer(control);
        var reader = Reader(control);

        await writer.WriteAsync(FrameType.Hello,
            Encoding.UTF8.GetBytes(Hello().ToJsonString()));

        var welcome = await ExpectJsonAsync(reader, FrameType.Welcome);
        return welcome["sessionId"]!.GetValue<string>();
    }

    private async Task<TcpClient> AttachMediaAsync(string sessionId)
    {
        var media = Connect();
        var writer = Writer(media);
        var attach = new JsonObject
        {
            ["v"] = HostSession.ProtocolVersion,
            ["kind"] = "media",
            ["sessionId"] = sessionId,
        };
        await writer.WriteAsync(FrameType.Hello, Encoding.UTF8.GetBytes(attach.ToJsonString()));

        using var ack = await Reader(media).ReadAsync().AsTask().WaitAsync(TimeSpan.FromSeconds(5));
        Assert.Equal(FrameType.Welcome, ack.Type);
        return media;
    }

    // ------------------------------------------------------------- tests

    [Fact]
    public async Task Handshake_assigns_a_session_and_reports_the_device()
    {
        using var control = Connect();
        var seen = new TaskCompletionSource<string>(TaskCreationOptions.RunContinuationsAsynchronously);
        _session.OnPeerConnected += p => seen.TrySetResult(p.DeviceName);

        var sessionId = await HandshakeAsync(control);

        Assert.False(string.IsNullOrWhiteSpace(sessionId));
        var device = await seen.Task.WaitAsync(TimeSpan.FromSeconds(5));
        Assert.Equal("Test Camera", device);
        Assert.Contains(_session.Peers, p => p.SessionId == sessionId);
    }

    [Fact]
    public async Task Media_channel_is_a_separate_socket_that_carries_video()
    {
        using var control = Connect();
        var sessionId = await HandshakeAsync(control);

        var csd = new byte[] { 0, 0, 0, 1, 0x67, 0x42, 0xC0, 0x1E };
        byte[]? csdSeen = null;
        byte[]? annexSeen = null;

        var configSeen = new TaskCompletionSource<StreamConfigView>(TaskCreationOptions.RunContinuationsAsynchronously);
        var frameSeen = new TaskCompletionSource<VideoFrameView>(TaskCreationOptions.RunContinuationsAsynchronously);

        _session.OnStreamConfig += (_, cfg) =>
        {
            // Views point into a pooled buffer that is recycled the moment the
            // callback returns, so anything kept beyond it must be copied here.
            // Reading them later yields recycled pool memory — which is exactly
            // what an earlier version of this test did.
            csdSeen = cfg.Csd.ToArray();
            configSeen.TrySetResult(cfg);
        };
        _session.OnVideoFrame += (_, frame) =>
        {
            annexSeen = frame.AnnexB.ToArray();
            frameSeen.TrySetResult(frame);
        };

        using var media = await AttachMediaAsync(sessionId);
        var writer = Writer(media);

        var config = new StreamConfigHeader(
            CodecId.H264, 0x42, 1280, 720, 30, 1, 6_000_000, 0, 0, 0, (uint)csd.Length);
        var configBytes = new byte[StreamConfigHeader.Size + csd.Length];
        config.Write(configBytes);
        csd.CopyTo(configBytes.AsSpan(StreamConfigHeader.Size));
        await writer.WriteAsync(FrameType.StreamConfig, configBytes);

        var annexB = new byte[] { 0, 0, 0, 1, 0x65, 0x11, 0x22, 0x33 };
        var video = new byte[VideoFrameHeader.Size + annexB.Length];
        new VideoFrameHeader(VideoFrameKind.Key, CodecId.H264, 7, 1_000_000, 33_333, 1280, 720)
            .Write(video);
        annexB.CopyTo(video.AsSpan(VideoFrameHeader.Size));
        await writer.WriteAsync(FrameType.VideoFrame, video);

        var cfg = await configSeen.Task.WaitAsync(TimeSpan.FromSeconds(5));
        Assert.Equal((ushort)1280, cfg.Width);
        Assert.Equal((ushort)720, cfg.Height);
        Assert.Equal(30.0, cfg.Fps, precision: 3);
        Assert.Equal(csd, csdSeen);

        var frame = await frameSeen.Task.WaitAsync(TimeSpan.FromSeconds(5));
        Assert.Equal(VideoFrameKind.Key, frame.Kind);
        Assert.Equal(7u, frame.Sequence);
        Assert.Equal(1_000_000, frame.PtsUs);
        Assert.Equal(annexB, annexSeen);
        Assert.True(frame.IsKey);
    }

    [Fact]
    public async Task Ping_is_answered_with_the_echo_and_the_hosts_clock()
    {
        using var control = Connect();
        await HandshakeAsync(control);
        var writer = Writer(control);
        var reader = Reader(control);

        var nonce = 0x0123456789ABCDEFL;
        var payload = new byte[8];
        System.Buffers.Binary.BinaryPrimitives.WriteInt64BigEndian(payload, nonce);

        var sw = System.Diagnostics.Stopwatch.StartNew();
        await writer.WriteAsync(FrameType.Ping, payload);

        using var pong = await reader.ReadAsync().AsTask().WaitAsync(TimeSpan.FromSeconds(5));
        Assert.Equal(FrameType.Pong, pong.Type);
        Assert.True(pong.Payload.Length >= 16, "PONG must carry the echo plus a timestamp");

        var echoed = System.Buffers.Binary.BinaryPrimitives.ReadInt64BigEndian(pong.Payload.Span);
        var responder = System.Buffers.Binary.BinaryPrimitives.ReadInt64BigEndian(pong.Payload.Span[8..]);
        Assert.Equal(nonce, echoed);
        Assert.True(responder > 0);
        Assert.True(sw.ElapsedMilliseconds < 5_000);
    }

    [Fact]
    public async Task Frames_larger_than_the_safety_limit_are_refused()
    {
        using var control = Connect();
        var writer = Writer(control);
        var reader = Reader(control);

        await writer.WriteAsync(FrameType.Hello, Encoding.UTF8.GetBytes(Hello().ToJsonString()));
        using var welcome = await reader.ReadAsync().AsTask().WaitAsync(TimeSpan.FromSeconds(5));
        Assert.Equal(FrameType.Welcome, welcome.Type);

        // FrameHeader.Write refuses to build an over-large header, so announce the
        // illegal length by hand — exactly what a hostile peer would do.
        var bytes = new byte[FrameHeader.Size];
        new FrameHeader(0, FrameType.Control).Write(bytes);
        var illegal = FrameHeader.MaxPayload + 1;
        bytes[0] = (byte)(illegal >> 24);
        bytes[1] = (byte)(illegal >> 16);
        bytes[2] = (byte)(illegal >> 8);
        bytes[3] = (byte)illegal;
        control.GetStream().Write(bytes, 0, bytes.Length);
        await control.GetStream().FlushAsync();

        // The host must refuse the frame and drop the peer rather than allocate.
        var deadline = DateTime.UtcNow.AddSeconds(5);
        while (_session.Peers.Count > 0 && DateTime.UtcNow < deadline)
            await Task.Delay(50);

        Assert.Empty(_session.Peers);
    }
}
