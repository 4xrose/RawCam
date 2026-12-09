using System.Buffers.Binary;

namespace RawCam.Core.Protocol;

/// <summary>
/// The 8-byte frame header:
/// <code>
///  0..3  payloadLength (BE, excludes the header itself)
///  4     type
///  5     flags
///  6..7  reserved (must be 0)
/// </code>
/// </summary>
public readonly struct FrameHeader
{
    public const int Size = 8;

    /// <summary>Hard safety limit; a peer sending more is disconnected.</summary>
    public const int MaxPayload = 16 * 1024 * 1024;

    /// <summary>Bit 7 marks an AEAD-encrypted payload (UDP channel only).</summary>
    public const byte FlagEncrypted = 0x80;

    /// <summary>Bit 0: this frame duplicates a preceding keyframe (UDP redundancy).</summary>
    public const byte FlagKeyframeDuplicate = 0x01;

    public FrameHeader(int payloadLength, FrameType type, byte flags = 0)
    {
        PayloadLength = payloadLength;
        Type = type;
        Flags = flags;
    }

    public int PayloadLength { get; }
    public FrameType Type { get; }
    public byte Flags { get; }

    public bool IsEncrypted => (Flags & FlagEncrypted) != 0;

    public void Write(Span<byte> destination)
    {
        if (destination.Length < Size)
            throw new ArgumentException($"need {Size} bytes, got {destination.Length}");
        if ((uint)PayloadLength > MaxPayload)
            throw new ArgumentOutOfRangeException(nameof(PayloadLength), PayloadLength, "exceeds MAX_PAYLOAD");

        BinaryPrimitives.WriteUInt32BigEndian(destination, (uint)PayloadLength);
        destination[4] = (byte)Type;
        destination[5] = Flags;
        destination[6] = 0;
        destination[7] = 0;
    }

    public static FrameHeader Parse(ReadOnlySpan<byte> source)
    {
        if (source.Length < Size)
            throw new ArgumentException($"need {Size} bytes, got {source.Length}");

        int length = checked((int)BinaryPrimitives.ReadUInt32BigEndian(source));
        if (length > MaxPayload)
            throw new InvalidDataException($"peer announced {length} bytes which exceeds MAX_PAYLOAD ({MaxPayload})");

        return new FrameHeader(length, (FrameType)source[4], source[5]);
    }

    public override string ToString() => $"{Type} len={PayloadLength} flags=0x{Flags:X2}";
}
