using Avalonia;

namespace RawCam.App;

internal static class Program
{
    [STAThread]
    public static void Main(string[] args)
    {
        InstallCrashLogging();
        BuildAvaloniaApp().StartWithClassicDesktopLifetime(args);
    }

    public static AppBuilder BuildAvaloniaApp() =>
        AppBuilder.Configure<App>()
            .UsePlatformDetect()
            .WithInterFont()
            .LogToTrace();

    /// <summary>
    /// RawCam owns a camera, a decoder and a native filter; when something goes
    /// wrong deep in that stack the OS may terminate the process without a managed
    /// stack trace. Everything we can capture is written to a log file so a failure
    /// is diagnosable after the fact instead of being a silent exit.
    /// </summary>
    private static void InstallCrashLogging()
    {
        var directory = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "RawCam");
        Directory.CreateDirectory(directory);
        var logPath = Path.Combine(directory, "crash.log");
        var heartbeatPath = Path.Combine(directory, "heartbeat.txt");

        void Write(string heading, string detail)
        {
            try
            {
                File.AppendAllText(logPath,
                    $"\r\n===== {heading} {DateTime.Now:yyyy-MM-dd HH:mm:ss} =====\r\n{detail}\r\n");
            }
            catch
            {
                // Never let logging be the reason the app fails to start.
            }
        }

        // A heartbeat that stops without a PROCESS EXIT line means the process was
        // terminated rather than shut down — the distinction that matters when a
        // native access violation leaves no managed stack behind.
        var heartbeat = new System.Threading.Timer(
            _ =>
            {
                try { File.WriteAllText(heartbeatPath, DateTime.Now.ToString("o")); }
                catch { /* the disk or the file may be busy; try again next tick */ }
            },
            null,
            TimeSpan.FromSeconds(2),
            TimeSpan.FromSeconds(2));

        // Keep it rooted so the timer is not collected.
        GC.KeepAlive(heartbeat);
        AppDomain.CurrentDomain.DomainUnload += (_, _) => GC.KeepAlive(heartbeat);

        Write("START", $"RawCam {System.Reflection.Assembly.GetEntryAssembly()?.GetName().Version} starting");

        AppDomain.CurrentDomain.UnhandledException += (_, e) =>
            Write("UNHANDLED", e.ExceptionObject?.ToString() ?? "unknown exception");

        TaskScheduler.UnobservedTaskException += (_, e) =>
            Write("UNOBSERVED TASK", e.Exception.ToString());

        AppDomain.CurrentDomain.ProcessExit += (_, _) =>
        {
            GC.KeepAlive(heartbeat);
            Write("PROCESS EXIT", "the process is shutting down normally");
        };

        Console.CancelKeyPress += (_, e) =>
        {
            e.Cancel = true;
            Write("CANCEL KEY", "Ctrl+C received");
        };
    }
}
