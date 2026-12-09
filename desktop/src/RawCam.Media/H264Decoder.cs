using FFmpeg.AutoGen;

namespace RawCam.Media;

/// <summary>
/// A decoded, display-ready frame. <see cref="Data"/> points at BGRA8 memory that is
/// owned by the decoder and recycled on the next call — copy it if you keep it.
/// </summary>
public readonly unsafe struct DecodedFrame
{
    public DecodedFrame(int width, int height, int stride, byte* data, long length, long ptsUs)
    {
        Width = width;
        Height = height;
        Stride = stride;
        Data = data;
        Length = length;
        PtsUs = ptsUs;
    }

    public int Width { get; }
    public int Height { get; }

    /// <summary>Bytes per row; may exceed <c>Width * 4</c> because of alignment.</summary>
    public int Stride { get; }

    public byte* Data { get; }
    public long Length { get; }
    public long PtsUs { get; }

    /// <summary>
    /// The frame pointer as an <see cref="IntPtr"/> so callers outside an unsafe
    /// context can hand the buffer on without taking a dependency on pointers.
    /// </summary>
    public IntPtr DataPtr => (IntPtr)Data;
}

/// <summary>
/// Low-latency H.264/HEVC decoder built on FFmpeg.
///
/// One instance is used from a single thread. Frames come out as BGRA via a single
/// swscale pass — enough for the CLI and the initial UI; the GPU zero-copy path
/// replaces the conversion later without changing this interface.
/// </summary>
public sealed unsafe class H264Decoder : IDisposable
{
    private readonly AVCodecID _codecId;
    private AVCodecContext* _context;
    private AVCodecParserContext* _parser;
    private AVPacket* _packet;
    private AVFrame* _frame;
    private SwsContext* _sws;
    private byte* _converted;
    private long _convertedCapacity;
    private bool _opened;
    private long _lastPtsUs;

    public H264Decoder(AVCodecID codecId = AVCodecID.AV_CODEC_ID_H264)
    {
        _codecId = codecId;
        _parser = ffmpeg.av_parser_init(codecId);
        _packet = ffmpeg.av_packet_alloc();
        _frame = ffmpeg.av_frame_alloc();
    }

    /// <summary>Number of frames produced since construction.</summary>
    public long FramesDecoded { get; private set; }

    /// <summary>Frames the decoder consumed but could not output (normal for H.264).</summary>
    public long DecoderErrors { get; private set; }

    public string? LastError { get; private set; }

    /// <summary>
    /// Feeds one access unit and invokes <paramref name="onFrame"/> for every frame
    /// the decoder produces.
    /// </summary>
    public void Decode(ReadOnlyMemory<byte> annexB, long ptsUs, Action<DecodedFrame> onFrame)
    {
        if (annexB.IsEmpty) return;

        fixed (byte* input = annexB.Span)
        {
            var pointer = input;
            var remaining = annexB.Length;

            while (remaining > 0)
            {
                byte* packetData = null;
                var packetSize = 0;
                var context = _context != null ? _context : EnsureContext();

                var parsed = ffmpeg.av_parser_parse2(
                    _parser, context,
                    &packetData, &packetSize,
                    pointer, remaining,
                    ptsUs, ptsUs, 0);

                if (parsed < 0)
                {
                    DecoderErrors++;
                    LastError = Describe(parsed);
                    return;
                }

                pointer += parsed;
                remaining -= parsed;

                if (packetSize <= 0) continue;

                _packet->data = packetData;
                _packet->size = packetSize;
                _packet->pts = ptsUs;
                _packet->dts = ptsUs;

                Pump(onFrame);
            }
        }
    }

    private void Pump(Action<DecodedFrame> onFrame)
    {
        var sendResult = ffmpeg.avcodec_send_packet(_context, _packet);
        if (sendResult < 0)
        {
            // EAGAIN means the decoder wants its output drained first — fall through
            // to the receive loop and retry the packet on the next call.
            if (sendResult != ffmpeg.AVERROR(ffmpeg.EAGAIN))
            {
                DecoderErrors++;
                LastError = Describe(sendResult);
            }
        }

        while (true)
        {
            var receiveResult = ffmpeg.avcodec_receive_frame(_context, _frame);
            if (receiveResult == ffmpeg.AVERROR(ffmpeg.EAGAIN) ||
                receiveResult == ffmpeg.AVERROR_EOF)
            {
                break;
            }
            if (receiveResult < 0)
            {
                DecoderErrors++;
                LastError = Describe(receiveResult);
                break;
            }

            Emit(onFrame);
            ffmpeg.av_frame_unref(_frame);
        }
    }

    private void Emit(Action<DecodedFrame> onFrame)
    {
        var frame = _frame;
        if (frame->width <= 0 || frame->height <= 0) return;

        var width = frame->width;
        var height = frame->height;

        // Row stride for tightly packed BGRA. NOTE: av_image_get_buffer_size returns
        // the *total* buffer size, not the stride — using it here asked for a 2.6 GB
        // allocation at 720p, av_malloc failed, and a null pointer reached swscale and
        // the renderer.
        var stride = width * 4;
        var required = (long)stride * height;

        if (_converted is null || _convertedCapacity < required)
        {
            if (_converted is not null) ffmpeg.av_free(_converted);
            _converted = (byte*)ffmpeg.av_malloc((ulong)required);
            _convertedCapacity = _converted is not null ? required : 0;
        }

        if (_converted is null)
        {
            DecoderErrors++;
            LastError = "out of memory allocating the conversion buffer";
            return;
        }

        byte* destination = _converted;
        var linesize = new int[4] { stride, 0, 0, 0 };
        var data = new byte*[4] { destination, null, null, null };

        _sws = ffmpeg.sws_getCachedContext(
            _sws,
            width, height, (AVPixelFormat)frame->format,
            width, height, AVPixelFormat.AV_PIX_FMT_BGRA,
            (int)SwsFlags.SWS_FAST_BILINEAR, null, null, null);

        if (_sws is null)
        {
            DecoderErrors++;
            LastError = "colour conversion setup failed";
            return;
        }

        var scaled = ffmpeg.sws_scale(
            _sws, frame->data, frame->linesize, 0, height,
            data, linesize);

        if (scaled <= 0)
        {
            DecoderErrors++;
            LastError = "colour conversion failed";
            return;
        }

        var ptsUs = frame->pts != ffmpeg.AV_NOPTS_VALUE ? frame->pts : _lastPtsUs;
        _lastPtsUs = ptsUs;
        FramesDecoded++;

        onFrame(new DecodedFrame(width, height, stride, _converted, required, ptsUs));
    }

    private AVCodecContext* EnsureContext()
    {
        if (_context is not null) return _context;

        var codec = ffmpeg.avcodec_find_decoder(_codecId);
        if (codec is null) throw new InvalidOperationException("FFmpeg has no decoder for this codec");

        _context = ffmpeg.avcodec_alloc_context3(codec);
        _context->flags2 |= ffmpeg.AV_CODEC_FLAG2_FAST;
        _context->thread_count = 0;   // let FFmpeg pick; the frame-level pool is cheap

        if (ffmpeg.avcodec_open2(_context, codec, null) < 0)
        {
            throw new InvalidOperationException("avcodec_open2 failed");
        }

        _opened = true;
        return _context;
    }

    private static string Describe(int error)
    {
        var buffer = stackalloc byte[1024];
        if (ffmpeg.av_strerror(error, buffer, 1024) < 0) return $"ffmpeg error {error}";
        return System.Runtime.InteropServices.Marshal.PtrToStringAnsi((IntPtr)buffer) ?? $"ffmpeg error {error}";
    }

    public void Dispose()
    {
        if (_sws is not null)
        {
            ffmpeg.sws_freeContext(_sws);
            _sws = null;
        }
        if (_converted is not null)
        {
            ffmpeg.av_free(_converted);
            _converted = null;
        }
        if (_parser is not null)
        {
            ffmpeg.av_parser_close(_parser);
            _parser = null;
        }

        var frame = _frame;
        if (frame is not null)
        {
            ffmpeg.av_frame_free(&frame);
            _frame = null;
        }

        var packet = _packet;
        if (packet is not null)
        {
            ffmpeg.av_packet_free(&packet);
            _packet = null;
        }

        var context = _context;
        if (_opened && context is not null)
        {
            ffmpeg.avcodec_free_context(&context);
            _context = null;
        }
    }
}
