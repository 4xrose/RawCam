using System.IO.MemoryMappedFiles;
using System.Runtime.InteropServices;
using Microsoft.Win32.SafeHandles;

namespace RawCam.App;

/// <summary>
/// Publishes decoded frames to the RawCam virtual camera DirectShow filter through
/// a named shared-memory block.
///
/// Layout is kept byte-identical to desktop/native/vcam/RawCamVirtualCamera.cpp:
/// a 64-byte header followed by two frame buffers, guarded by a named mutex so a
/// consumer never reads a half-written frame.
/// </summary>
public sealed unsafe class VirtualCameraFeeder : IDisposable
{
    private const string MappingName = "Local\\RawCam.VirtualCamera.v1";
    private const string MutexName = "Local\\RawCam.VirtualCamera.v1.mutex";
    private const uint Magic = 0x43564352;      // 'RCVC'
    private const uint Version = 1;
    private const int HeaderBytes = 64;

    [StructLayout(LayoutKind.Sequential, Pack = 4)]
    private struct SharedHeader
    {
        public uint Magic;
        public uint Version;
        public uint Width;
        public uint Height;
        public uint Stride;
        public uint Fps;
        public uint Sequence;
        public uint BufferIndex;
        public uint State;
        public uint UpdatedAtMs;
        public uint LastReadMs;
        public uint Reserved0;
        public uint Reserved1;
        public uint Reserved2;
        public uint Reserved3;
        public uint Reserved4;
    }

    /// <summary>
    /// How long after the last consumer read we stop copying frames. Without this
    /// the feeder would push ~180 MB/s into shared memory at 1080p30 even when no
    /// application has the virtual camera open.
    /// </summary>
    private const int ConsumerIdleMs = 1000;

    private static readonly int HeaderSize = sizeof(SharedHeader);

    private readonly object _gate = new();
    private MemoryMappedFile? _mapping;
    private MemoryMappedViewAccessor? _accessor;
    private Mutex? _mutex;
    private byte* _view;
    private long _capacity;
    private bool _disposed;

    public int FrameWidth { get; private set; }
    public int FrameHeight { get; private set; }

    public long FramesPublished { get; private set; }

    /// <summary>Frames not copied because nothing was consuming the camera.</summary>
    public long SkippedFrames { get; private set; }

    /// <summary>Creates (or attaches to) the shared block. Safe to call repeatedly.</summary>
    public bool TryOpen(int width, int height, int fps)
    {
        if (_disposed) return false;
        if (_view != null && FrameWidth == width && FrameHeight == height) return true;

        var stride = width * 4;
        var total = HeaderBytes + 2L * stride * height;

        lock (_gate)
        {
            CloseLocked();

            try
            {
                _mapping = MemoryMappedFile.CreateOrOpen(MappingName, total, MemoryMappedFileAccess.ReadWrite);
                _accessor = _mapping.CreateViewAccessor(0, total, MemoryMappedFileAccess.ReadWrite);
                _mutex = new Mutex(false, MutexName);
            }
            catch (Exception)
            {
                CloseLocked();
                return false;
            }

            SafeMemoryMappedViewHandle handle = _accessor.SafeMemoryMappedViewHandle;
            byte* raw = null;
            handle.AcquirePointer(ref raw);
            _view = raw;
            _capacity = total;

            var header = (SharedHeader*)_view;
            header->Magic = Magic;
            header->Version = Version;
            header->Width = (uint)width;
            header->Height = (uint)height;
            header->Stride = (uint)stride;
            header->Fps = (uint)fps;
            header->State = 0;
            header->Sequence = 0;
            header->BufferIndex = 0;
        }

        FrameWidth = width;
        FrameHeight = height;
        return true;
    }

    /// <summary>
    /// Publishes one BGRA frame. Safe to call from the decode thread.
    /// </summary>
    /// <remarks>
    /// The whole body runs under <c>_gate</c> because <see cref="Dispose"/> can
    /// release the mapped view from the UI thread at any moment; dereferencing
    /// <c>_view</c> outside the lock is a use-after-free, and a native access
    /// violation there kills the process without a managed stack trace.
    /// </remarks>
    public void Publish(IntPtr source, int sourceStride, int width, int height, int fps)
    {
        if (_disposed || source == IntPtr.Zero || width <= 0 || height <= 0) return;

        var src = (byte*)source;
        var stride = width * 4;

        lock (_gate)
        {
            if (!TryOpen(width, height, fps)) return;
            if (_view == null) return;

            var lockTaken = false;
            try
            {
                _mutex?.WaitOne(100, false);
                lockTaken = true;

                var header = (SharedHeader*)_view;
                var now = unchecked((uint)Environment.TickCount);

                // Skip only once we are live and nobody has watched recently: after
                // MarkIdle the block is state=0, and skipping then would leave the
                // reader waiting for a state the writer will never set again.
                var consumerActive = unchecked(now - header->LastReadMs) < ConsumerIdleMs;
                if (header->State == 1 && !consumerActive && header->Sequence != 0)
                {
                    SkippedFrames++;
                    return;
                }

                var index = header->BufferIndex ^ 1;
                var destination = _view + HeaderBytes + (long)index * stride * height;

                if (sourceStride == stride)
                {
                    Buffer.MemoryCopy(src, destination, (long)stride * height, (long)stride * height);
                }
                else
                {
                    for (var y = 0; y < height; y++)
                    {
                        Buffer.MemoryCopy(
                            src + (long)y * sourceStride,
                            destination + (long)y * stride,
                            stride,
                            stride);
                    }
                }

                header->Width = (uint)width;
                header->Height = (uint)height;
                header->Stride = (uint)stride;
                header->Fps = (uint)fps;
                header->BufferIndex = (uint)index;
                header->State = 1;
                header->UpdatedAtMs = now;
                // Published last: a reader that sees a new sequence sees a complete frame.
                header->Sequence = header->Sequence + 1;

                FramesPublished++;
            }
            finally
            {
                if (lockTaken) _mutex?.ReleaseMutex();
            }
        }
    }

    /// <summary>Marks the feed inactive so consumers show "no signal".</summary>
    public void MarkIdle()
    {
        if (_disposed) return;
        lock (_gate)
        {
            if (_view == null) return;
            var lockTaken = false;
            try
            {
                _mutex?.WaitOne(100, false);
                lockTaken = true;
                ((SharedHeader*)_view)->State = 0;
            }
            finally
            {
                if (lockTaken) _mutex?.ReleaseMutex();
            }
        }
    }

    private void CloseLocked()
    {
        if (_view != null && _accessor != null)
        {
            try { ((SharedHeader*)_view)->State = 0; } catch { /* the view may be going away */ }
            _accessor.SafeMemoryMappedViewHandle.ReleasePointer();
            _view = null;
        }
        _accessor?.Dispose();
        _accessor = null;
        _mapping?.Dispose();
        _mapping = null;
        _capacity = 0;
    }

    public void Dispose()
    {
        if (_disposed) return;
        lock (_gate)
        {
            CloseLocked();
            _disposed = true;
        }
        GC.SuppressFinalize(this);
    }
}
