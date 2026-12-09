using Avalonia;
using Avalonia.Controls.ApplicationLifetimes;
using Avalonia.Markup.Xaml;

namespace RawCam.App;

public class App : Application
{
    public override void Initialize() => AvaloniaXamlLoader.Load(this);

    public override void OnFrameworkInitializationCompleted()
    {
        if (ApplicationLifetime is IClassicDesktopStyleApplicationLifetime desktop)
        {
            desktop.MainWindow = new MainWindow(ParseArgs(desktop.Args));
        }

        base.OnFrameworkInitializationCompleted();
    }

    /// <summary>
    /// Extracts the handful of options the window understands. Kept deliberately
    /// small: RawCam is an app, not a command-line tool.
    /// </summary>
    internal static WindowOptions ParseArgs(string[]? args)
    {
        string? snapshotPath = null;
        var afterFrames = 90;
        if (args is null) return new WindowOptions(snapshotPath, afterFrames);

        for (var i = 0; i < args.Length; i++)
        {
            if (args[i] == "--snapshot" && i + 1 < args.Length)
            {
                snapshotPath = args[++i];
            }
            else if (args[i] == "--after" && i + 1 < args.Length &&
                     int.TryParse(args[++i], out var frames))
            {
                afterFrames = frames;
            }
        }

        return new WindowOptions(snapshotPath, afterFrames);
    }
}

public sealed record WindowOptions(string? SnapshotPath = null, int SnapshotAfterFrames = 90);
