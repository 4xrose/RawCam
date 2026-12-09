using System.Buffers.Binary;
using System.Text;

namespace RawCam.Core.Protocol;

/// <summary>24-byte fixed header that precedes every Annex-B access unit.</summary>
public readonly struct VideoFrameHeader
{
    public const int Size = 24;

    public VideoFrameHeader(
        VideoFrameKind kind, CodecId codec, uint sequence, long ptsUs,
        uint durationUs, ushort width, ushort height)
    {
        Kind = kind;
        Codec = codec;
        Sequence = sequence;
        PtsUs = ptsUs;
        DurationUs = durationUs;
        Width = width;
        Height = height;
    }

    public VideoFrameKind Kind { get; }
    public CodecId Codec { get; }
    public uint Sequence { get; }
    /// <summary>Capture timestamp in microseconds on the camera's monotonic clock.</summary>
    public long PtsUs { get; }
    public uint DurationUs { get; }
    public ushort Width { get; }
    public ushort Height { get; }
    public bool IsKey => Kind == VideoFrameKind.Key;

    public void Write(Span<byte> destination)
    {
        if (destination.Length < Size) throw new ArgumentException($"need {Size} bytes");
        destination[0] = (byte)Kind;
        destination[1] = (byte)Codec;
        destination[2] = 0;
        destination[3] = 0;
        BinaryPrimitives.WriteUInt32BigEndian(destination[4..], Sequence);
        BinaryPrimitives.WriteInt64BigEndian(destination[8..], PtsUs);
        BinaryPrimitives.WriteUInt32BigEndian(destination[16..], DurationUs);
        BinaryPrimitives.WriteUInt16BigEndian(destination[20..], Width);
        BinaryPrimitives.WriteUInt16BigEndian(destination[22..], Height);
    }

    public static VideoFrameHeader Parse(ReadOnlySpan<byte> source)
    {
        if (source.Length < Size) throw new InvalidDataException($"video frame shorter than {Size} bytes");
        var kind = (VideoFrameKind)source[0];
        if (kind != VideoFrameKind.Key && kind != VideoFrameKind.Delta && kind != VideoFrameKind.ConfigOnly)
            throw new InvalidDataException($"unknown video frame kind 0x{source[0]:X2}");
        return new VideoFrameHeader(
            kind,
            (CodecId)source[1],
            BinaryPrimitives.ReadUInt32BigEndian(source[4..]),
            BinaryPrimitives.ReadInt64BigEndian(source[8..]),
            BinaryPrimitives.ReadUInt32BigEndian(source[16..]),
            BinaryPrimitives.ReadUInt16BigEndian(source[20..]),
            BinaryPrimitives.ReadUInt16BigEndian(source[22..]));
    }
}

/// <summary>22-byte fixed header for <see cref="FrameType.StreamConfig"/> plus variable csd.</summary>
public readonly struct StreamConfigHeader
{
    public const int Size = 22;

    public StreamConfigHeader(
        CodecId codec, byte profile, ushort width, ushort height,
        ushort fpsNum, ushort fpsDen, uint bitrate,
        byte rotation, byte colorRange, ushort colorSpace, uint csdLength)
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
        CsdLength = csdLength;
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
    public uint CsdLength { get; }

    public double Fps => FpsDen == 0 ? 0 : (double)FpsNum / FpsDen;

    public void Write(Span<byte> destination)
    {
        if (destination.Length < Size) throw new ArgumentException($"need {Size} bytes");
        destination[0] = (byte)Codec;
        destination[1] = Profile;
        BinaryPrimitives.WriteUInt16BigEndian(destination[2..], Width);
        BinaryPrimitives.WriteUInt16BigEndian(destination[4..], Height);
        BinaryPrimitives.WriteUInt16BigEndian(destination[6..], FpsNum);
        BinaryPrimitives.WriteUInt16BigEndian(destination[8..], FpsDen);
        BinaryPrimitives.WriteUInt32BigEndian(destination[10..], Bitrate);
        destination[14] = Rotation;
        destination[15] = ColorRange;
        BinaryPrimitives.WriteUInt16BigEndian(destination[16..], ColorSpace);
        BinaryPrimitives.WriteUInt32BigEndian(destination[18..], CsdLength);
    }

    public static StreamConfigHeader Parse(ReadOnlySpan<byte> source)
    {
        if (source.Length < Size) throw new InvalidDataException($"stream config shorter than {Size} bytes");
        var header = new StreamConfigHeader(
            (CodecId)source[0],
            source[1],
            BinaryPrimitives.ReadUInt16BigEndian(source[2..]),
            BinaryPrimitives.ReadUInt16BigEndian(source[4..]),
            BinaryPrimitives.ReadUInt16BigEndian(source[6..]),
            BinaryPrimitives.ReadUInt16BigEndian(source[8..]),
            BinaryPrimitives.ReadUInt32BigEndian(source[10..]),
            source[14],
            source[15],
            BinaryPrimitives.ReadUInt16BigEndian(source[16..]),
            BinaryPrimitives.ReadUInt32BigEndian(source[18..]));
        if (Size + header.CsdLength > source.Length)
            throw new InvalidDataException("stream config csd overruns the payload");
        return header;
    }
}

public readonly struct AudioConfig
{
    public const int Size = 12;
    public AudioConfig(CodecId codec, byte channels, uint sampleRate, uint bitrate)
    {
        Codec = codec; Channels = channels; SampleRate = sampleRate; Bitrate = bitrate;
    }

    public CodecId Codec { get; }
    public byte Channels { get; }
    public ushort Reserved { get; }
    public uint SampleRate { get; }
    public uint Bitrate { get; }

    public void Write(Span<byte> destination)
    {
        if (destination.Length < Size) throw new ArgumentException($"need {Size} bytes");
        destination[0] = (byte)Codec;
        destination[1] = Channels;
        destination[2] = 0;
        destination[3] = 0;
        BinaryPrimitives.WriteUInt32BigEndian(destination[4..], SampleRate);
        BinaryPrimitives.WriteUInt32BigEndian(destination[8..], Bitrate);
    }

    public static AudioConfig Parse(ReadOnlySpan<byte> source)
    {
        if (source.Length < Size) throw new InvalidDataException($"audio config shorter than {Size} bytes");
        return new AudioConfig(
            (CodecId)source[0],
            source[1],
            BinaryPrimitives.ReadUInt32BigEndian(source[4..]),
            BinaryPrimitives.ReadUInt32BigEndian(source[8..]));
    }
}

public readonly struct AudioFrameHeader
{
    public const int Size = 12;
    public AudioFrameHeader(long ptsUs, uint samples)
    {
        PtsUs = ptsUs; Samples = samples;
    }

    public long PtsUs { get; }
    public uint Samples { get; }

    public void Write(Span<byte> destination)
    {
        if (destination.Length < Size) throw new ArgumentException($"need {Size} bytes");
        BinaryPrimitives.WriteInt64BigEndian(destination, PtsUs);
        BinaryPrimitives.WriteUInt32BigEndian(destination[8..], Samples);
    }

    public static AudioFrameHeader Parse(ReadOnlySpan<byte> source)
    {
        if (source.Length < Size) throw new InvalidDataException($"audio frame shorter than {Size} bytes");
        return new AudioFrameHeader(
            BinaryPrimitives.ReadInt64BigEndian(source),
            BinaryPrimitives.ReadUInt32BigEndian(source[8..]));
    }
}

/// <summary>Annex-B helpers shared by both ends of the pipe.</summary>
public static class AnnexB
{
    private static readonly byte[] StartCode4 = [0, 0, 0, 1];
    private static readonly byte[] StartCode3 = [0, 0, 1];

    public static bool HasStartCode(ReadOnlySpan<byte> data)
        => data.Length >= 4 && data[0] == 0 && data[1] == 0 && (data[2] == 1 || (data[2] == 0 && data[3] == 1));

    /// <summary>
    /// Finds the first NAL unit of the given type (e.g. 7 = SPS, 8 = PPS, 5 = IDR)
    /// in an Annex-B stream. Returns the slice (including its start code) or empty.
    /// </summary>
    public static ReadOnlySpan<byte> FindNal(ReadOnlySpan<byte> annexB, byte nalType)
    {
        int i = 0;
        while (i + 3 < annexB.Length)
        {
            int start;
            int scLen;
            if (annexB[i] == 0 && annexB[i + 1] == 0 && annexB[i + 2] == 1)
            {
                start = i; scLen = 3;
            }
            else if (i + 4 <= annexB.Length && annexB[i] == 0 && annexB[i + 1] == 0 && annexB[i + 2] == 0 && annexB[i + 3] == 1)
            {
                start = i; scLen = 4;
            }
            else
            {
                i++;
                continue;
            }

            int headerIndex = start + scLen;
            if (headerIndex >= annexB.Length) break;
            byte type = (byte)(annexB[headerIndex] & 0x1F);
            if (type == nalType)
            {
                int next = FindNextStartCode(annexB, headerIndex + 1);
                return annexB[start..(next < 0 ? annexB.Length : next)];
            }
            i = headerIndex + 1;
        }
        return default;
    }

    private static int FindNextStartCode(ReadOnlySpan<byte> data, int from)
    {
        for (int i = from; i + 3 <= data.Length; i++)
        {
            if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) return i;
            if (i + 4 <= data.Length && data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 0 && data[i + 3] == 1) return i;
        }
        return -1;
    }

    /// <summary>True if the access unit already begins with SPS/PPS/SEI before its slice.</summary>
    public static bool ContainsParameterSets(ReadOnlySpan<byte> annexB)
        => !FindNal(annexB, 7).IsEmpty || !FindNal(annexB, 8).IsEmpty;

    public static void AppendStartCode(StringBuilder sb, byte nalType) { }
    public static ReadOnlySpan<byte> StartCode4Bytes => StartCode4;
    public static ReadOnlySpan<byte> StartCode3Bytes => StartCode3;
}
