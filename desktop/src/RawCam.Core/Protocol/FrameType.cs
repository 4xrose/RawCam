namespace RawCam.Core.Protocol;

/// <summary>
/// RawCam wire protocol frame types. Values are frozen by docs/PROTOCOL.md —
/// never renumber, only append.
/// </summary>
public enum FrameType : byte
{
    Hello = 0x01,
    Welcome = 0x02,
    Auth = 0x03,
    AuthOk = 0x04,

    Control = 0x10,
    Event = 0x11,

    StreamConfig = 0x20,
    VideoFrame = 0x21,
    VideoCommand = 0x22,

    AudioConfig = 0x30,
    AudioFrame = 0x31,

    Ping = 0x7E,
    Pong = 0x7F,

    Error = 0xF0,
    Goodbye = 0xFC,
}

public enum CodecId : byte
{
    H264 = 1,
    Hevc = 2,
    Av1 = 3,
    Mjpeg = 4,
}

public enum VideoFrameKind : byte
{
    Key = 1,
    Delta = 2,
    ConfigOnly = 3,
}

/// <summary>Roles as declared in the handshake.</summary>
public static class Role
{
    public const byte Host = 0x01;      // PC
    public const byte Camera = 0x02;    // phone
}

/// <summary>
/// Protocol-wide constants shared by both implementations.
/// Deliberately not named <c>Protocol</c>: inside the
/// <c>RawCam.Core.Protocol</c> namespace that name resolves to the namespace
/// itself rather than the type, which silently breaks every reference.
/// </summary>
public static class WireProtocol
{
    /// <summary>Major protocol version carried in HELLO/WELCOME.</summary>
    public const int Version = 1;

    public const byte RoleHost = Role.Host;
    public const byte RoleCamera = Role.Camera;

    /// <summary>Label mixed into the pairing HMAC so proofs cannot be replayed elsewhere.</summary>
    public const string AuthContext = "rawcam-auth-v1";
}
