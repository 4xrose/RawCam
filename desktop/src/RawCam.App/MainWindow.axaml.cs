using Avalonia.Controls;
using Avalonia.Interactivity;

namespace RawCam.App;

public partial class MainWindow : Window
{
    private readonly MainWindowViewModel _viewModel = new();

    public MainWindow() : this(new WindowOptions())
    {
    }

    public MainWindow(WindowOptions options)
    {
        InitializeComponent();
        DataContext = _viewModel;

        // The preview surface must exist before the first frame arrives, so it is
        // wired here rather than lazily from a loaded handler.
        _viewModel.AttachView(VideoSurface);

        if (options.SnapshotPath is { } snapshotPath)
        {
            _viewModel.RequestSnapshot(snapshotPath, options.SnapshotAfterFrames);
        }

        // Render the whole window from inside the process: screen capture on this
        // machine returns stale frames, so this is the only reliable way to verify
        // the chrome as well as the picture.
        _viewModel.SnapshotSaved += path =>
        {
            var windowPath = path + ".window.png";
            if (VideoView.RenderVisualToPng(this, Bounds.Width, Bounds.Height, RenderScaling, windowPath))
            {
                _viewModel.StatusDetail = $"window snapshot: {windowPath}";
            }
        };

        Opened += async (_, _) =>
        {
            _viewModel.RefreshVirtualCameraState();
            await _viewModel.StartAsync();
        };
        Closed += (_, _) => _viewModel.Dispose();
    }

    private void OnSwitchCamera(object? sender, RoutedEventArgs e) =>
        _viewModel.SwitchCamera();

    private void OnToggleVirtualCamera(object? sender, RoutedEventArgs e) =>
        _viewModel.ToggleVirtualCamera();
}
