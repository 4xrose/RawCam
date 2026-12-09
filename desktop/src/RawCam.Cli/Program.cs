using System.Buffers.Binary;
using System.Diagnostics;
using RawCam.Core.Protocol;
using RawCam.Core.Session;
using RawCam.Media;

namespace RawCam.Cli;

/// <summary>
/// Headless RawCam host. Exists to prove the pipeline end to end and to produce
/// numbers (latency, fps, decode cost, drops) without a UI in the way.
/// </summary>
internal static class Program
{
    private static long _frames;
    private static long _bytes;
    private static long _decodeNanos;
    private static long _decodeCalls;
    private static double _lastLatencyMs;
    private static double _lastTransitMs;
    private static double _maxLatencyMs;
    private static double _sumLatencyMs;
    private static long _latencySamples;

    private static int _savedFrames;

    private static async Task<int> Main(string[] args)
    {
        var port = 7420;
        var duration = TimeSpan.Zero;
        string? outDir = null;
        var saveCount = 0;
        byte[]? secret = null;
        var enableTls = true;

        for (var i = 0; i < args.Length; i++)
        {
            switch (args[i])
            {
                case "--port" when i + 1 < args.Length:
                    port = int.Parse(args[++i]);
                    break;
                case "--for" when i + 1 < args.Length:
                    duration = TimeSpan.FromSeconds(double.Parse(args[++i]));
                    break;
                case "--out" when i + 1 < args.Length:
                    outDir = args[++i];
                    break;
                case "--save" when i + 1 < args.Length:
                    saveCount = int.Parse(args[++i]);
                    break;
                case "--pair" when i + 1 < args.Length:
                    secret = Convert.FromBase64String(args[++i]);
                    break;
                case "--no-tls":
                    enableTls = false;
                    break;
                case "--help":
                    Console.WriteLine("""
                        rawcam-host — receive a RawCam stream from a phone

                          --port N        listen port (default 5555)
                          --for SECONDS   stop after N seconds (default: run forever)
                          --out DIR       where to write saved frames
                          --save N        save the first N decoded frames as BMP
                          --pair B64      require a pairing secret (base64, 16+ bytes)
                        """);
                    return 0;
                default:
                    Console.Error.WriteLine($"unknown argument: {args[i]}");
                    return 2;
            }
        }

        if (outDir is not null) Directory.CreateDirectory(outDir);

        using var cts = new CancellationTokenSource();
        Console.CancelKeyPress += (_, e) =>
        {
            e.Cancel = true;
            cts.Cancel();
        };

        var options = new HostSessionOptions
        {
            Port = port,
            PairingSecret = secret,
            EnableTls = enableTls,
        };
        await using var session = new HostSession(options);

        session.OnNotice += notice =>
            Console.WriteLine($"[{DateTime.Now:HH:mm:ss}] {notice.Level,-5} {notice.Message}");

        H264Decoder? decoder = null;
        CodecId activeCodec = CodecId.H264;

        session.OnStreamConfig += (peer, config) =>
        {
            Console.WriteLine(
                $"[{DateTime.Now:HH:mm:ss}] video  {config.Width}x{config.Height} " +
                $"@ {config.Fps:0.#}fps {config.Codec} profile={config.Profile} " +
                $"csd={config.Csd.Length}B bitrate={config.Bitrate / 1000}kbps");

            try
            {
                decoder?.Dispose();
                decoder = new H264Decoder(
                    config.Codec == CodecId.Hevc
                        ? FFmpeg.AutoGen.AVCodecID.AV_CODEC_ID_HEVC
                        : FFmpeg.AutoGen.AVCodecID.AV_CODEC_ID_H264);
                activeCodec = config.Codec;
            }
            catch (Exception ex)
            {
                // A decoder failure must not take the media loop down with it —
                // frames keep arriving and we still want the counters.
                Console.WriteLine($"[{DateTime.Now:HH:mm:ss}] error   decoder init failed: " +
                    $"{ex.GetType().Name}: {ex.Message}");
                decoder = null;
            }
        };

        session.OnVideoFrame += (peer, frame) =>
        {
            try
            {
                HandleFrame(peer, frame);
            }
            catch (Exception ex)
            {
                Console.WriteLine($"[{DateTime.Now:HH:mm:ss}] error   frame handler: " +
                    $"{ex.GetType().Name}: {ex.Message}");
            }
        };

        void HandleFrame(CameraPeer peer, RawCam.Core.Session.VideoFrameView frame)
        {
            // Count first: a decode failure must never hide that frames arrived.
            Interlocked.Increment(ref _frames);
            Interlocked.Add(ref _bytes, frame.AnnexB.Length);

            var receiveUs = Environment.TickCount64 * 1000L;
            var offset = peer.CameraToHostOffsetUs;
            if (!double.IsNaN(offset))
            {
                var captureUs = frame.PtsUs + offset;
                _lastTransitMs = (receiveUs - captureUs) / 1000.0;
            }

            var localDecoder = decoder;
            if (localDecoder is null) return;

            var stopwatch = Stopwatch.StartNew();
            localDecoder.Decode(frame.AnnexB, frame.PtsUs, decoded =>
            {
                var now = Environment.TickCount64 * 1000L;
                if (!double.IsNaN(offset))
                {
                    var latency = (now - (frame.PtsUs + offset)) / 1000.0;
                    _lastLatencyMs = latency;
                    _sumLatencyMs += latency;
                    _latencySamples++;
                    if (latency > _maxLatencyMs) _maxLatencyMs = latency;
                }

                if (outDir is not null && _savedFrames < saveCount)
                {
                    var path = Path.Combine(outDir, $"frame_{_savedFrames:D4}.bmp");
                    WriteBmp(path, decoded);
                    _savedFrames++;
                    Console.WriteLine($"[{DateTime.Now:HH:mm:ss}] saved   {path}");
                }
            });
            stopwatch.Stop();

            Interlocked.Add(ref _decodeNanos, stopwatch.ElapsedTicks * 1_000_000_000L / Stopwatch.Frequency);
            Interlocked.Increment(ref _decodeCalls);
        }

        await session.StartAsync(cts.Token).ConfigureAwait(false);
        Console.WriteLine($"[{DateTime.Now:HH:mm:ss}] info    waiting for a phone " +
            $"(adb reverse tcp:{session.Port} tcp:{session.Port})");

        var statsTimer = new Timer(_ => PrintStats(session), null,
            TimeSpan.FromSeconds(1), TimeSpan.FromSeconds(1));

        try
        {
            if (duration > TimeSpan.Zero)
            {
                await Task.Delay(duration, cts.Token).ConfigureAwait(false);
            }
            else
            {
                await Task.Delay(Timeout.Infinite, cts.Token).ConfigureAwait(false);
            }
        }
        catch (OperationCanceledException)
        {
        }

        statsTimer.Dispose();
        PrintStats(session, final: true);
        decoder?.Dispose();
        return 0;
    }

    private static void PrintStats(HostSession session, bool final = false)
    {
        var frames = Interlocked.Read(ref _frames);
        var bytes = Interlocked.Read(ref _bytes);
        var decodeNanos = Interlocked.Read(ref _decodeNanos);
        var decodeCalls = Interlocked.Read(ref _decodeCalls);

        var peers = session.Peers;
        var peer = peers.FirstOrDefault();

        var avgDecodeMs = decodeCalls > 0 ? decodeNanos / decodeCalls / 1_000_000.0 : 0;
        var avgLatencyMs = _latencySamples > 0 ? _sumLatencyMs / _latencySamples : 0;

        var peerStats = peer is null
            ? "no peer"
            : $"rtt={peer.RttMs:0.0}ms frames={peer.FramesReceived} drops={peer.DroppedFrames}";

        Console.WriteLine(
            $"[{DateTime.Now:HH:mm:ss}] stats   frames={frames} " +
            $"bytes={bytes / 1024}KiB decode={avgDecodeMs:0.00}ms " +
            $"latency last={_lastLatencyMs:0.0}ms avg={avgLatencyMs:0.0}ms max={_maxLatencyMs:0.0}ms " +
            $"transit={_lastTransitMs:0.0}ms {peerStats}");

        if (final)
        {
            Console.WriteLine($"[{DateTime.Now:HH:mm:ss}] done    {frames} frames, " +
                $"{avgLatencyMs:0.0}ms average latency over {_latencySamples} samples");
        }
    }

    /// <summary>Minimal 24-bit BMP writer — enough to eyeball a frame with no image library.</summary>
    private static unsafe void WriteBmp(string path, in DecodedFrame frame)
    {
        var width = frame.Width;
        var height = frame.Height;
        if (frame.Data is null || width <= 0 || height <= 0 ||
            frame.Stride < width * 4 || frame.Length < (long)frame.Stride * height)
        {
            return;
        }

        var rowSize = ((width * 3 + 3) / 4) * 4;
        var pixelSize = rowSize * height;
        var fileSize = 54 + pixelSize;

        using var stream = File.Create(path);
        Span<byte> header = stackalloc byte[54];
        header.Clear();
        header[0] = (byte)'B';
        header[1] = (byte)'M';
        BinaryPrimitives.WriteInt32LittleEndian(header[2..], fileSize);
        BinaryPrimitives.WriteInt32LittleEndian(header[10..], 54);
        BinaryPrimitives.WriteInt32LittleEndian(header[14..], 40);
        BinaryPrimitives.WriteInt32LittleEndian(header[18..], width);
        BinaryPrimitives.WriteInt32LittleEndian(header[22..], height);
        BinaryPrimitives.WriteInt16LittleEndian(header[26..], 1);
        BinaryPrimitives.WriteInt16LittleEndian(header[28..], 24);
        BinaryPrimitives.WriteInt32LittleEndian(header[34..], pixelSize);
        BinaryPrimitives.WriteInt32LittleEndian(header[38..], 2835);
        BinaryPrimitives.WriteInt32LittleEndian(header[42..], 2835);
        stream.Write(header);

        var row = new byte[rowSize];
        for (var y = height - 1; y >= 0; y--)
        {
            var source = frame.Data + (long)y * frame.Stride;
            for (var x = 0; x < width; x++)
            {
                var b = source[x * 4];
                var g = source[x * 4 + 1];
                var r = source[x * 4 + 2];
                row[x * 3] = b;
                row[x * 3 + 1] = g;
                row[x * 3 + 2] = r;
            }
            stream.Write(row, 0, rowSize);
        }
    }
}
