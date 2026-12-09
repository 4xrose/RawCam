using System.Buffers;

namespace RawCam.Core.Protocol;

/// <summary>A protocol frame whose payload is rented from <see cref="ArrayPool{T}"/>.</summary>
/// <remarks>
/// Exactly one owner: whoever received it must <see cref="Dispose"/> it. Copying the
/// reference and disposing twice returns the buffer to the pool twice, which corrupts
/// unrelated data — so treat a frame as single-use and never store it beyond the
/// scope that read it.
/// </remarks>
public sealed class Frame : IDisposable
{
    private byte[]? _buffer;
    private int _length;

    internal Frame(in FrameHeader header, byte[] buffer, int length)
    {
        Header = header;
        _buffer = buffer;
        _length = length;
        Payload = buffer.AsMemory(0, length);
    }

    public FrameHeader Header { get; }
    public FrameType Type => Header.Type;
    public ReadOnlyMemory<byte> Payload { get; }

    public void Dispose()
    {
        var buffer = _buffer;
        if (buffer is null) return;
        _buffer = null;
        _length = 0;
        ArrayPool<byte>.Shared.Return(buffer);
    }
}

/// <summary>
/// Reads length-prefixed frames from a stream. A single instance is not thread-safe;
/// readers and writers are independent so media and control can run concurrently.
/// </summary>
public sealed class FrameReader
{
    private readonly Stream _stream;
    private readonly byte[] _headerBuffer = ArrayPool<byte>.Shared.Rent(FrameHeader.Size);

    public FrameReader(Stream stream) => _stream = stream;

    /// <summary>
    /// Reads the next frame. Throws <see cref="EndOfStreamException"/> on a clean peer
    /// disconnect and <see cref="InvalidDataException"/> on a malformed/hostile frame.
    /// </summary>
    public async ValueTask<Frame> ReadAsync(CancellationToken cancellationToken = default)
    {
        var headerMemory = _headerBuffer.AsMemory(0, FrameHeader.Size);
        await _stream.ReadExactlyAsync(headerMemory, cancellationToken).ConfigureAwait(false);

        var header = FrameHeader.Parse(_headerBuffer.AsSpan(0, FrameHeader.Size));

        byte[] payload = ArrayPool<byte>.Shared.Rent(header.PayloadLength);
        try
        {
            await _stream.ReadExactlyAsync(payload.AsMemory(0, header.PayloadLength), cancellationToken)
                .ConfigureAwait(false);
        }
        catch
        {
            ArrayPool<byte>.Shared.Return(payload);
            throw;
        }

        return new Frame(header, payload, header.PayloadLength);
    }

    public void DisposeBuffer() => ArrayPool<byte>.Shared.Return(_headerBuffer);
}

/// <summary>
/// Writes frames as a single contiguous buffer so a frame never fragments into two
/// TCP segments (which would interact badly with <c>TCP_NODELAY</c>).
/// </summary>
public sealed class FrameWriter
{
    private readonly Stream _stream;
    private readonly SemaphoreSlim _gate = new(1, 1);

    public FrameWriter(Stream stream) => _stream = stream;

    public async ValueTask WriteAsync(
        FrameType type,
        ReadOnlyMemory<byte> payload,
        byte flags = 0,
        CancellationToken cancellationToken = default)
    {
        if (payload.Length > FrameHeader.MaxPayload)
            throw new ArgumentOutOfRangeException(nameof(payload), payload.Length, "exceeds MAX_PAYLOAD");

        var buffer = ArrayPool<byte>.Shared.Rent(FrameHeader.Size + payload.Length);
        try
        {
            var header = new FrameHeader(payload.Length, type, flags);
            header.Write(buffer.AsSpan(0, FrameHeader.Size));
            payload.Span.CopyTo(buffer.AsSpan(FrameHeader.Size));

            await _gate.WaitAsync(cancellationToken).ConfigureAwait(false);
            try
            {
                await _stream.WriteAsync(
                    buffer.AsMemory(0, FrameHeader.Size + payload.Length),
                    cancellationToken).ConfigureAwait(false);
                await _stream.FlushAsync(cancellationToken).ConfigureAwait(false);
            }
            finally
            {
                _gate.Release();
            }
        }
        finally
        {
            ArrayPool<byte>.Shared.Return(buffer);
        }
    }

    public ValueTask WriteJsonAsync(
        FrameType type,
        string json,
        CancellationToken cancellationToken = default)
        => WriteAsync(type, System.Text.Encoding.UTF8.GetBytes(json), cancellationToken: cancellationToken);
}
