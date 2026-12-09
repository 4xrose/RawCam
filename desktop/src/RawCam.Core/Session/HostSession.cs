using System.Net;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Authentication;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using RawCam.Core.Protocol;

namespace RawCam.Core.Session;

public sealed class HostSessionOptions
{
    public int Port { get; set; } = 7420;
    public IPAddress BindAddress { get; set; } = IPAddress.Any;

    /// <summary>When set, cameras must present an HMAC proof derived from this secret.</summary>
    public byte[]? PairingSecret { get; set; }

    public string DeviceName { get; set; } = Environment.MachineName;

    /// <summary>
    /// TLS identity for the session. When null the session runs in the clear,
    /// which is only used by tests that need to drive the framing directly.
    /// </summary>
    public Security.TlsIdentity? TlsIdentity { get; set; }

    /// <summary>
    /// Set to false by tests and by <c>rawcam-host --no-tls</c>. Production
    /// clients leave this on: video and control are not meant to be readable
    /// by anything between the phone and the PC.
    /// </summary>
    public bool EnableTls { get; set; } = true;
}

/// <summary>Raised for every state change worth showing in a UI.</summary>
public sealed record SessionNotice(string Level, string Message);

/// <summary>
/// The PC side of a RawCam session: listens, performs the handshake, then keeps a
/// control channel and a media channel alive for each connected phone.
/// </summary>
public sealed class HostSession : IAsyncDisposable
{
    private static readonly JsonDocumentOptions JsonOptions = new()
    {
        CommentHandling = JsonCommentHandling.Skip,
        AllowTrailingCommas = true,
    };

    private readonly HostSessionOptions _options;
    private readonly CancellationTokenSource _cts = new();
    private readonly List<CameraPeer> _peers = new();
    private readonly object _peerGate = new();

    private TcpListener? _listener;

    public HostSession(HostSessionOptions options) => _options = options;

    /// <summary>Fired whenever a camera attaches, detaches, or logs something.</summary>
    public event Action<SessionNotice>? OnNotice;

    /// <summary>Fired with the decoded video access unit of every received frame.</summary>
    public event Action<CameraPeer, VideoFrameView>? OnVideoFrame;

    /// <summary>Fired when a camera publishes a new decoder configuration.</summary>
    public event Action<CameraPeer, StreamConfigView>? OnStreamConfig;

    public event Action<CameraPeer>? OnPeerConnected;
    public event Action<CameraPeer>? OnPeerDisconnected;

    public IReadOnlyList<CameraPeer> Peers
    {
        get { lock (_peerGate) return _peers.ToArray(); }
    }

    public int Port { get; private set; }

    public async Task StartAsync(CancellationToken cancellationToken = default)
    {
        // Mint the TLS identity before listening so the first connection is
        // already encrypted; the fingerprint it produces is what a phone pins.
        if (_options.TlsIdentity is null && _options.EnableTls)
        {
            try
            {
                _options.TlsIdentity = Security.TlsIdentity.LoadOrCreate();
                Notice("info", "tls identity " +
                    _options.TlsIdentity.FingerprintGrouped);
            }
            catch (Exception ex)
            {
                Notice("error", $"could not create a TLS identity: {ex.Message}");
                throw;
            }
        }

        _listener = new TcpListener(_options.BindAddress, _options.Port);
        _listener.Start();
        Port = ((IPEndPoint)_listener.LocalEndpoint).Port;

        Notice("info", $"listening on port {Port}");

        _ = Task.Run(() => AcceptLoopAsync(_cts.Token), CancellationToken.None);
        await Task.CompletedTask;
    }

    private async Task AcceptLoopAsync(CancellationToken token)
    {
        while (!token.IsCancellationRequested)
        {
            TcpClient client;
            try
            {
                client = await _listener!.AcceptTcpClientAsync(token).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (Exception ex)
            {
                Notice("error", $"accept failed: {ex.Message}");
                continue;
            }

            _ = Task.Run(() => HandleConnectionAsync(client, token), token);
        }
    }

    private async Task HandleConnectionAsync(TcpClient client, CancellationToken token)
    {
        try
        {
            client.NoDelay = true;
            client.ReceiveBufferSize = 1 << 20;
            client.SendBufferSize = 1 << 20;

            System.IO.Stream stream = client.GetStream();
            if (_options.TlsIdentity is { } identity)
            {
                var ssl = new SslStream(stream, leaveInnerStreamOpen: false);
                try
                {
                    await ssl.AuthenticateAsServerAsync(
                        new SslServerAuthenticationOptions
                        {
                            ServerCertificate = identity.Certificate,
                            ClientCertificateRequired = false,
                            EnabledSslProtocols = SslProtocols.Tls13 | SslProtocols.Tls12,
                            CertificateRevocationCheckMode = X509RevocationMode.NoCheck,
                        },
                        token).ConfigureAwait(false);
                }
                catch (Exception ex) when (ex is IOException or AuthenticationException)
                {
                    // Almost always a camera that is not speaking TLS yet, or a
                    // client that rejected the pinned fingerprint. Say so instead
                    // of letting the socket die silently.
                    Notice("warn", $"TLS handshake failed: {ex.Message}");
                    client.Dispose();
                    return;
                }
                stream = ssl;
            }

            var reader = new FrameReader(stream);
            var writer = new FrameWriter(stream);

            var first = await reader.ReadAsync(token).ConfigureAwait(false);
            using (first)
            {
                var probe = Parse(first.Payload);
                if (probe is JsonObject json &&
                    json.TryGetPropertyValue("kind", out var kind) &&
                    kind is JsonValue kindValue &&
                    kindValue.TryGetValue<string>(out var kindName) &&
                    kindName == "media")
                {
                    AttachMedia(client, stream, reader, writer, json, token);
                    return;
                }

                await RunControlAsync(client, stream, reader, writer, probe, token).ConfigureAwait(false);
            }
        }
        catch (OperationCanceledException)
        {
            client.Dispose();
        }
        catch (Exception ex)
        {
            Notice("debug", $"connection dropped: {ex.Message}");
            client.Dispose();
        }
    }

    private static JsonNode? Parse(ReadOnlyMemory<byte> payload)
    {
        try
        {
            return JsonNode.Parse(payload.Span);
        }
        catch (JsonException)
        {
            return null;
        }
    }

    // ------------------------------------------------------------- control

    private async Task RunControlAsync(
        TcpClient client,
        System.IO.Stream stream,
        FrameReader reader,
        FrameWriter writer,
        JsonNode? helloNode,
        CancellationToken token)
    {
        if (helloNode is not JsonObject hello || hello["kind"]?.GetValue<string>() != null)
        {
            await SendError(writer, "bad_frame", "expected HELLO", fatal: true).ConfigureAwait(false);
            client.Dispose();
            return;
        }

        var version = hello["v"]?.GetValue<int>() ?? 1;
        if (version > ProtocolVersion)
        {
            await SendError(writer, "unsupported_version",
                $"camera speaks protocol v{version}, this app supports v{ProtocolVersion}",
                fatal: true).ConfigureAwait(false);
            client.Dispose();
            return;
        }

        var deviceName = hello["device"]?["name"]?.GetValue<string>() ?? "unknown device";
        var sessionId = Guid.NewGuid().ToString("N");

        var welcome = new JsonObject
        {
            ["v"] = ProtocolVersion,
            ["sessionId"] = sessionId,
            ["role"] = Role.Host,
            ["mediaPort"] = 0,
            ["requireAuth"] = _options.PairingSecret is not null,
            ["nonce"] = Convert.ToBase64String(RandomNumberGenerator.GetBytes(16)),
            ["clock"] = new JsonObject
            {
                ["t0"] = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() * 1000,
                ["mono0"] = Environment.TickCount64 * 1000,
            },
        };
        await writer.WriteAsync(FrameType.Welcome, Encoding.UTF8.GetBytes(welcome.ToJsonString()), cancellationToken: token)
            .ConfigureAwait(false);

        // ---- optional authentication -----------------------------------
        if (_options.PairingSecret is not null)
        {
            var authFrame = await reader.ReadAsync(token).ConfigureAwait(false);
            using (authFrame)
            {
                if (authFrame.Type != FrameType.Auth)
                {
                    await SendError(writer, "auth_failed", "authentication required", fatal: true)
                        .ConfigureAwait(false);
                    client.Dispose();
                    return;
                }

                var auth = JsonNode.Parse(authFrame.Payload.Span) as JsonObject;
                var proof = auth?["proof"]?.GetValue<string>();
                var clientNonceB64 = auth?["clientNonce"]?.GetValue<string>();
                if (proof is null || clientNonceB64 is null ||
                    !VerifyProof(_options.PairingSecret, clientNonceB64, welcome["nonce"]!.GetValue<string>(), proof))
                {
                    Notice("warn", $"rejected pairing attempt from {deviceName}");
                    await SendError(writer, "auth_failed", "pairing code was not accepted", fatal: true)
                        .ConfigureAwait(false);
                    client.Dispose();
                    return;
                }

                var tokenBytes = RandomNumberGenerator.GetBytes(32);
                var authOk = new JsonObject
                {
                    ["ok"] = true,
                    ["deviceId"] = sessionId,
                    ["issuedAt"] = DateTimeOffset.UtcNow.ToUnixTimeSeconds(),
                    ["token"] = Convert.ToBase64String(tokenBytes),
                };
                await writer.WriteAsync(FrameType.AuthOk, Encoding.UTF8.GetBytes(authOk.ToJsonString()),
                        cancellationToken: token)
                    .ConfigureAwait(false);
            }
        }

        var peer = new CameraPeer(sessionId, deviceName, client, stream, writer, this);
        lock (_peerGate) _peers.Add(peer);
        Notice("info", $"{deviceName} connected ({sessionId[..8]})");
        OnPeerConnected?.Invoke(peer);

        try
        {
            await peer.RunControlLoopAsync(reader, token).ConfigureAwait(false);
        }
        finally
        {
            lock (_peerGate) _peers.Remove(peer);
            OnPeerDisconnected?.Invoke(peer);
            Notice("info", $"{deviceName} disconnected");
            client.Dispose();
        }
    }

    private void AttachMedia(
        TcpClient client,
        System.IO.Stream stream,
        FrameReader reader,
        FrameWriter writer,
        JsonObject attach,
        CancellationToken token)
    {
        var sessionId = attach["sessionId"]?.GetValue<string>();
        CameraPeer? peer;
        lock (_peerGate) peer = _peers.FirstOrDefault(p => p.SessionId == sessionId);

        if (peer is null)
        {
            Notice("warn", "media channel attached for an unknown session");
            client.Dispose();
            return;
        }

        var ack = new JsonObject { ["v"] = ProtocolVersion, ["sessionId"] = sessionId };
        writer.WriteAsync(FrameType.Welcome, Encoding.UTF8.GetBytes(ack.ToJsonString()),
                cancellationToken: token)
            .AsTask().GetAwaiter().GetResult();

        peer.AttachMedia(client, reader);
        Notice("info", $"{peer.DeviceName}: media channel open");
    }

    // ------------------------------------------------------------- helpers

    internal void Notice(string level, string message)
        => OnNotice?.Invoke(new SessionNotice(level, message));

    internal void RaiseVideoFrame(CameraPeer peer, in VideoFrameView frame)
        => OnVideoFrame?.Invoke(peer, frame);

    internal void RaiseStreamConfig(CameraPeer peer, StreamConfigView config)
        => OnStreamConfig?.Invoke(peer, config);

    private static Task SendError(FrameWriter writer, string code, string message, bool fatal)
    {
        var json = new JsonObject
        {
            ["code"] = code,
            ["message"] = message,
            ["fatal"] = fatal,
        };
        return writer.WriteAsync(FrameType.Error, Encoding.UTF8.GetBytes(json.ToJsonString())).AsTask();
    }

    private static bool VerifyProof(byte[] secret, string clientNonceB64, string serverNonceB64, string proofB64)
    {
        try
        {
            var clientNonce = Convert.FromBase64String(clientNonceB64);
            var serverNonce = Convert.FromBase64String(serverNonceB64);
            var expected = ComputeProof(secret, clientNonce, serverNonce);
            var provided = Convert.FromBase64String(proofB64);
            return CryptographicOperations.FixedTimeEquals(expected, provided);
        }
        catch (FormatException)
        {
            return false;
        }
    }

    /// <summary>HMAC-SHA256(secret, "rawcam-auth-v1" || clientNonce || serverNonce).</summary>
    public static byte[] ComputeProof(byte[] secret, byte[] clientNonce, byte[] serverNonce)
    {
        using var hmac = IncrementalHash.CreateHMAC(HashAlgorithmName.SHA256, secret);
        hmac.AppendData(Encoding.ASCII.GetBytes(WireProtocol.AuthContext));
        hmac.AppendData(clientNonce);
        hmac.AppendData(serverNonce);
        return hmac.GetHashAndReset();
    }

    public const int ProtocolVersion = 1;

    public async ValueTask DisposeAsync()
    {
        await _cts.CancelAsync().ConfigureAwait(false);
        _listener?.Stop();
        lock (_peerGate)
        {
            foreach (var peer in _peers) peer.Dispose();
            _peers.Clear();
        }
        _cts.Dispose();
    }
}
