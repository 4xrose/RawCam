using System.Runtime.InteropServices;
using Avalonia;
using Avalonia.Controls;
using Avalonia.Media;
using Avalonia.Media.Imaging;
using Avalonia.Threading;

namespace RawCam.App;

/// <summary>
/// Renders decoded frames with a double buffer so the decode thread never touches
/// Avalonia's UI thread beyond a cheap invalidation request.
///
/// decode thread ──copy──► back buffer ──(UI thread)──► WriteableBitmap ──► screen
///
/// The back buffer is only ever written while holding the gate and only ever read
/// while holding it, so a frame can never be shown half-written.
/// </summary>
public sealed unsafe class VideoView : Control
{
    private readonly object _gate = new();

    private IntPtr _back;
    private int _backStride;
    private int _backWidth;
    private int _backHeight;
    private long _backCapacity;

    private bool _pending;
    private WriteableBitmap? _bitmap;

    private int _frameWidth;
    private int _frameHeight;

    public int FrameWidth => _frameWidth;
    public int FrameHeight => _frameHeight;

    /// <summary>Frames presented since construction — a cheap liveness signal.</summary>
    public long FramesPresented { get; private set; }

    /// <summary>
    /// Writes the most recently rendered frame to <paramref name="path"/> as a PNG.
    /// Used by <c>--snapshot</c> to verify real pixels reached the screen without
    /// depending on desktop compositing.
    /// </summary>
    public bool SaveSnapshot(string path)
    {
        lock (_gate)
        {
            if (_bitmap is null) return false;
            using var stream = File.Create(path);
            _bitmap.Save(stream);
            return true;
        }
    }

    public bool HasFrame
    {
        get { lock (_gate) return _bitmap is not null; }
    }

    /// <summary>
    /// Renders an arbitrary visual to a PNG. Used to snapshot the whole window from
    /// inside the process, which sidesteps desktop compositing entirely (screen
    /// capture on this machine returns stale frames).
    /// </summary>
    public static bool RenderVisualToPng(Avalonia.Visual visual, double width, double height,
        double scaling, string path)
    {
        if (width <= 0 || height <= 0) return false;
        var pixelWidth = (int)Math.Ceiling(width * scaling);
        var pixelHeight = (int)Math.Ceiling(height * scaling);
        if (pixelWidth <= 0 || pixelHeight <= 0) return false;

        using var target = new RenderTargetBitmap(new PixelSize(pixelWidth, pixelHeight));
        target.Render(visual);
        using var stream = File.Create(path);
        target.Save(stream);
        return true;
    }

    /// <summary>
    /// Copies a BGRA frame. Safe to call from any thread.
    /// </summary>
    public void Present(int width, int height, IntPtr source, int sourceStride)
    {
        if (source == IntPtr.Zero || width <= 0 || height <= 0 || sourceStride < width * 4) return;
        PresentCore(width, height, (byte*)source, sourceStride);
    }

    public void Present(int width, int height, byte* source, int sourceStride) =>
        PresentCore(width, height, source, sourceStride);

    private void PresentCore(int width, int height, byte* source, int sourceStride)
    {
        if (source is null || width <= 0 || height <= 0 || sourceStride < width * 4) return;

        var requiredStride = width * 4;
        var required = (long)requiredStride * height;

        lock (_gate)
        {
            if (_back == IntPtr.Zero || _backCapacity < required)
            {
                if (_back != IntPtr.Zero) Marshal.FreeHGlobal(_back);
                _back = Marshal.AllocHGlobal((IntPtr)required);
                _backCapacity = required;
                _backStride = requiredStride;
            }

            var destination = (byte*)_back;
            for (var y = 0; y < height; y++)
            {
                Buffer.MemoryCopy(
                    source + (long)y * sourceStride,
                    destination + (long)y * _backStride,
                    _backStride,
                    requiredStride);
            }

            _backWidth = width;
            _backHeight = height;
            _pending = true;
        }

        Dispatcher.UIThread.Post(InvalidateVisual, DispatcherPriority.Render);
    }

    public override void Render(DrawingContext context)
    {
        lock (_gate)
        {
            if (_pending && _back != IntPtr.Zero)
            {
                CopyToFrontBuffer();
                _pending = false;
            }
        }

        var bitmap = _bitmap;
        if (bitmap is null) return;

        var bounds = new Rect(Bounds.Size);
        if (bounds.Width <= 0 || bounds.Height <= 0) return;

        // Letterbox rather than stretch: a webcam feed must keep its aspect ratio.
        var source = new Rect(0, 0, bitmap.PixelSize.Width, bitmap.PixelSize.Height);
        var scale = Math.Min(bounds.Width / source.Width, bounds.Height / source.Height);
        var drawWidth = source.Width * scale;
        var drawHeight = source.Height * scale;
        var dest = new Rect(
            (bounds.Width - drawWidth) / 2,
            (bounds.Height - drawHeight) / 2,
            drawWidth,
            drawHeight);

        context.DrawImage(bitmap, source, dest);
    }

    private void CopyToFrontBuffer()
    {
        var width = _backWidth;
        var height = _backHeight;
        if (width <= 0 || height <= 0) return;

        if (_bitmap is null || _bitmap.PixelSize.Width != width ||
            _bitmap.PixelSize.Height != height)
        {
            _bitmap?.Dispose();
            // Defaults to BGRA8888/Premul, which is exactly what swscale produced.
            _bitmap = new WriteableBitmap(
                new PixelSize(width, height),
                new Vector(96, 96));
        }

        using var framebuffer = _bitmap.Lock();
        var destination = (byte*)framebuffer.Address;
        var rowBytes = framebuffer.RowBytes;
        var source = (byte*)_back;
        var copyWidth = (long)width * 4;

        if (rowBytes == _backStride)
        {
            Buffer.MemoryCopy(source, destination, (long)rowBytes * height, copyWidth * height);
        }
        else
        {
            for (var y = 0; y < height; y++)
            {
                Buffer.MemoryCopy(
                    source + (long)y * _backStride,
                    destination + (long)y * rowBytes,
                    rowBytes,
                    copyWidth);
            }
        }

        FramesPresented++;
        _frameWidth = width;
        _frameHeight = height;
    }

    protected override void OnDetachedFromVisualTree(
        Avalonia.VisualTreeAttachmentEventArgs e)
    {
        base.OnDetachedFromVisualTree(e);
        lock (_gate)
        {
            if (_back != IntPtr.Zero)
            {
                Marshal.FreeHGlobal(_back);
                _back = IntPtr.Zero;
                _backCapacity = 0;
                _pending = false;
            }
        }
    }
}
