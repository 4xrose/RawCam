using System.Buffers.Binary;
using RawCam.Core.Protocol;
using RawCam.Core.Session;
using Xunit;

namespace RawCam.Core.Tests;

/// <summary>
/// Conformance tests for the parts of docs/PROTOCOL.md that both implementations
/// must agree on byte for byte. If these fail, the Kotlin side is wrong too.
/// </summary>
public class ProtocolTests
{
    // ------------------------------------------------------------- framing

    [Fact]
    public void FrameHeader_round_trips()
    {
        var buffer = new byte[FrameHeader.Size];
        new FrameHeader(1234, FrameType.VideoFrame, FrameHeader.FlagKeyframeDuplicate)
            .Write(buffer);

        var parsed = FrameHeader.Parse(buffer);
        Assert.Equal(1234, parsed.PayloadLength);
        Assert.Equal(FrameType.VideoFrame, parsed.Type);
        Assert.Equal(FrameHeader.FlagKeyframeDuplicate, parsed.Flags);
        Assert.False(parsed.IsEncrypted);
    }

    [Fact]
    public void FrameHeader_is_big_endian()
    {
        var buffer = new byte[FrameHeader.Size];
        new FrameHeader(0x00123456, FrameType.Ping).Write(buffer);

        Assert.Equal(0x00, buffer[0]);
        Assert.Equal(0x12, buffer[1]);
        Assert.Equal(0x34, buffer[2]);
        Assert.Equal(0x56, buffer[3]);
        Assert.Equal(0, buffer[6]);   // reserved must be zero
        Assert.Equal(0, buffer[7]);
    }

    /// <summary>
    /// Builds a header that announces an illegal length. <see cref="FrameHeader.Write"/>
    /// refuses to produce one, which is correct — the limit has to be enforced on the
    /// reading side, because that is the side that allocates.
    /// </summary>
    private static byte[] HeaderAnnouncing(int payloadLength)
    {
        var buffer = new byte[FrameHeader.Size];
        new FrameHeader(0, FrameType.Control).Write(buffer);
        buffer[0] = (byte)(payloadLength >> 24);
        buffer[1] = (byte)(payloadLength >> 16);
        buffer[2] = (byte)(payloadLength >> 8);
        buffer[3] = (byte)payloadLength;
        return buffer;
    }

    [Fact]
    public void FrameHeader_rejects_payloads_over_the_safety_limit()
    {
        var buffer = HeaderAnnouncing(FrameHeader.MaxPayload + 1);
        Assert.Throws<InvalidDataException>(() => FrameHeader.Parse(buffer));
    }

    [Fact]
    public void FrameHeader_accepts_exactly_the_limit()
    {
        var buffer = HeaderAnnouncing(FrameHeader.MaxPayload);
        Assert.Equal(FrameHeader.MaxPayload, FrameHeader.Parse(buffer).PayloadLength);
    }

    [Fact]
    public void FrameHeader_rejects_truncated_input()
    {
        var buffer = new byte[FrameHeader.Size - 1];
        Assert.Throws<ArgumentException>(() => FrameHeader.Parse(buffer));
    }

    // -------------------------------------------------------- video frames

    [Fact]
    public void VideoFrameHeader_round_trips()
    {
        var original = new VideoFrameHeader(
            VideoFrameKind.Key, CodecId.H264, sequence: 42, ptsUs: 987654321012,
            durationUs: 33333, width: 1920, height: 1080);

        var buffer = new byte[VideoFrameHeader.Size];
        original.Write(buffer);

        var parsed = VideoFrameHeader.Parse(buffer);
        Assert.Equal(VideoFrameKind.Key, parsed.Kind);
        Assert.Equal(CodecId.H264, parsed.Codec);
        Assert.Equal(42u, parsed.Sequence);
        Assert.Equal(987654321012, parsed.PtsUs);
        Assert.Equal(33333u, parsed.DurationUs);
        Assert.Equal((ushort)1920, parsed.Width);
        Assert.Equal((ushort)1080, parsed.Height);
        Assert.True(parsed.IsKey);
    }

    [Theory]
    [InlineData(0)]      // not a documented kind
    [InlineData(4)]
    [InlineData(255)]
    public void VideoFrameHeader_rejects_unknown_frame_kinds(int kind)
    {
        var buffer = new byte[VideoFrameHeader.Size];
        new VideoFrameHeader(VideoFrameKind.Delta, CodecId.H264, 1, 0, 0, 640, 480).Write(buffer);
        buffer[0] = (byte)kind;

        Assert.Throws<InvalidDataException>(() => VideoFrameHeader.Parse(buffer));
    }

    [Fact]
    public void VideoFrameHeader_reports_payloads_shorter_than_the_header()
    {
        var buffer = new byte[VideoFrameHeader.Size - 1];
        Assert.Throws<InvalidDataException>(() => VideoFrameHeader.Parse(buffer));
    }

    // ------------------------------------------------------- stream config

    [Fact]
    public void StreamConfigHeader_round_trips_with_csd()
    {
        var csd = new byte[] { 0, 0, 0, 1, 0x67, 0x42, 0xC0, 0x1E };
        var original = new StreamConfigHeader(
            CodecId.H264, profile: 0x42, width: 1280, height: 720,
            fpsNum: 30, fpsDen: 1, bitrate: 6_000_000,
            rotation: 0, colorRange: 0, colorSpace: 0, csdLength: (uint)csd.Length);

        var buffer = new byte[StreamConfigHeader.Size + csd.Length];
        original.Write(buffer);
        csd.CopyTo(buffer.AsSpan(StreamConfigHeader.Size));

        var parsed = StreamConfigHeader.Parse(buffer);
        Assert.Equal(CodecId.H264, parsed.Codec);
        Assert.Equal((ushort)1280, parsed.Width);
        Assert.Equal((ushort)720, parsed.Height);
        Assert.Equal(30.0, parsed.Fps, precision: 5);
        Assert.Equal(6_000_000u, parsed.Bitrate);
        Assert.Equal(csd.Length, (int)parsed.CsdLength);
        Assert.Equal(csd, buffer.AsSpan(StreamConfigHeader.Size, csd.Length).ToArray());
    }

    [Fact]
    public void StreamConfigHeader_rejects_a_csd_that_overruns_the_payload()
    {
        var original = new StreamConfigHeader(
            CodecId.H264, 0x42, 1280, 720, 30, 1, 6_000_000, 0, 0, 0,
            csdLength: 1024);                                 // lies about the size

        var buffer = new byte[StreamConfigHeader.Size];
        original.Write(buffer);

        Assert.Throws<InvalidDataException>(() => StreamConfigHeader.Parse(buffer));
    }

    // ------------------------------------------------------------ annex-B

    private static byte[] BuildStream(params byte[][] nals)
    {
        using var ms = new MemoryStream();
        foreach (var nal in nals)
        {
            ms.Write(new byte[] { 0, 0, 0, 1 });
            ms.Write(nal);
        }
        return ms.ToArray();
    }

    [Fact]
    public void AnnexB_finds_parameter_sets_and_idr()
    {
        var sps = new byte[] { 0x67, 0x42, 0xC0, 0x1E };
        var pps = new byte[] { 0x68, 0xCE, 0x38, 0x80 };
        var idr = new byte[] { 0x65, 0x88, 0x84, 0x00, 0x33 };
        var stream = BuildStream(sps, pps, idr);

        Assert.False(AnnexB.ContainsParameterSets(default));     // empty input
        Assert.True(AnnexB.ContainsParameterSets(stream));
        Assert.False(AnnexB.ContainsParameterSets(BuildStream(idr)));  // slice only

        // FindNal returns the NAL including its start code, which is what a
        // receiver needs in order to feed a decoder without re-framing.
        var found = AnnexB.FindNal(stream, 7);
        Assert.Equal(new byte[] { 0, 0, 0, 1 }.Concat(sps).ToArray(), found.ToArray());
        Assert.Equal(new byte[] { 0, 0, 0, 1 }.Concat(idr).ToArray(), AnnexB.FindNal(stream, 5).ToArray());
        Assert.Equal(new byte[] { 0, 0, 0, 1 }.Concat(pps).ToArray(), AnnexB.FindNal(stream, 8).ToArray());
    }

    [Fact]
    public void AnnexB_handles_three_byte_start_codes()
    {
        var stream = new byte[] { 0, 0, 1, 0x67, 0x42, 0, 0, 1, 0x65, 0x88 };
        Assert.True(AnnexB.ContainsParameterSets(stream));
        Assert.Equal(5, AnnexB.FindNal(stream, 5).Length);       // 00 00 01 65 88
    }

    [Fact]
    public void AnnexB_finding_a_missing_nal_returns_empty_not_garbage()
    {
        var stream = BuildStream(new byte[] { 0x67, 0x42 }, new byte[] { 0x65, 0x88 });
        Assert.True(AnnexB.FindNal(stream, 9).IsEmpty);
        Assert.True(AnnexB.FindNal(stream, 7).Length > 0);
    }

    // ------------------------------------------------------------- pairing

    [Fact]
    public void Pairing_proof_is_deterministic_and_context_bound()
    {
        var secret = new byte[32];
        for (var i = 0; i < secret.Length; i++) secret[i] = (byte)i;
        var client = Enumerable.Range(0, 16).Select(i => (byte)(i * 3)).ToArray();
        var server = Enumerable.Range(0, 16).Select(i => (byte)(i * 7)).ToArray();

        var a = HostSession.ComputeProof(secret, client, server);
        var b = HostSession.ComputeProof(secret, client, server);
        Assert.Equal(a, b);
        Assert.Equal(32, a.Length);                              // HMAC-SHA256

        // Swapping the nonces must change the proof, otherwise a captured proof
        // could be replayed against a different session.
        Assert.NotEqual(a, HostSession.ComputeProof(secret, server, client));

        // A different secret must produce a different proof.
        var other = (byte[])secret.Clone();
        other[0] ^= 0xFF;
        Assert.NotEqual(a, HostSession.ComputeProof(other, client, server));
    }

    [Fact]
    public void Pairing_proof_matches_the_cross_implementation_vector()
    {
        // Computed independently in Python and asserted by the Android suite
        // (ProtocolConformanceTest), so the two implementations cannot drift.
        var secret = Enumerable.Range(0, 32).Select(i => (byte)i).ToArray();
        var client = Enumerable.Range(0, 16).Select(i => (byte)(i * 3)).ToArray();
        var server = Enumerable.Range(0, 16).Select(i => (byte)(i * 7)).ToArray();

        var expected = Convert.FromHexString(
            "61b2a72f4bb94248536de54e1ebf47b953c8bb3165a036b286100b2435227dae");

        Assert.Equal(expected, HostSession.ComputeProof(secret, client, server));
    }

    [Fact]
    public void Protocol_version_matches_the_documented_value()
    {
        Assert.Equal(1, HostSession.ProtocolVersion);
        Assert.Equal(WireProtocol.AuthContext, "rawcam-auth-v1");
        Assert.Equal(WireProtocol.RoleHost, Role.Host);
        Assert.Equal(WireProtocol.RoleCamera, Role.Camera);
    }
}
