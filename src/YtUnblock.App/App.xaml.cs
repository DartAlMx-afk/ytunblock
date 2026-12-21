using System.Windows;
using YtUnblock.App.Services;
using MessageBox = System.Windows.MessageBox;

namespace YtUnblock.App;

public partial class App : System.Windows.Application
{
    /// <summary>Set by --screenshot &lt;path&gt; for automated verification builds.</summary>
    public static string? ScreenshotPath { get; private set; }

    /// <summary>Optional screenshot view: main (default), settings, error.</summary>
    public static string? ScreenshotView { get; private set; }

    /// <summary>QA hook: open this URL instead of the configured start page.</summary>
    public static string? StartUrl { get; private set; }

    public static int? WindowWidth { get; private set; }

    public static int? WindowHeight { get; private set; }

    /// <summary>True when the process was started by the Startup-folder shortcut.</summary>
    public static bool IsAutostartLaunch { get; private set; }

    /// <summary>QA hook: run one full autotune after the page opens (used for verification).</summary>
    public static bool RunAutotuneOnStart { get; private set; }

    /// <summary>QA hook: cancel the QA autotune after a few seconds to verify recovery.</summary>
    public static bool CancelAutotune { get; private set; }

    protected override void OnStartup(StartupEventArgs e)
    {
        ScreenshotPath = ReadValue(e.Args, "--screenshot");
        ScreenshotView = ReadValue(e.Args, "--view");
        StartUrl = ReadValue(e.Args, "--url");
        WindowWidth = ReadInt(e.Args, "--width");
        WindowHeight = ReadInt(e.Args, "--height");
        IsAutostartLaunch = e.Args.Any(a =>
            string.Equals(a, StartupManager.AutostartArgument, StringComparison.OrdinalIgnoreCase));
        RunAutotuneOnStart = e.Args.Any(a =>
            string.Equals(a, "--autotune", StringComparison.OrdinalIgnoreCase));
        CancelAutotune = e.Args.Any(a =>
            string.Equals(a, "--autotune-cancel", StringComparison.OrdinalIgnoreCase));

        DispatcherUnhandledException += (_, args) =>
        {
            Services.AppLogger.Instance.Error("Unhandled dispatcher exception", args.Exception);
            MessageBox.Show(
                args.Exception.Message,
                "YtUnblock — непредвиденная ошибка",
                MessageBoxButton.OK,
                MessageBoxImage.Error);
            args.Handled = true;
        };

        base.OnStartup(e);

        // The window is created here instead of StartupUri so a Startup-folder
        // launch can stay in the tray without flashing a foreground window.
        var window = new MainWindow();
        MainWindow = window;

        if (ScreenshotPath is not null)
        {
            window.Show();
        }
        else if (window.StartHiddenRequested)
        {
            _ = window.StartHiddenAsync();
        }
        else
        {
            window.Show();
        }
    }

    private static string? ReadValue(string[] args, string name)
    {
        var index = Array.FindIndex(args, a => string.Equals(a, name, StringComparison.OrdinalIgnoreCase));
        return index >= 0 && index + 1 < args.Length ? args[index + 1] : null;
    }

    private static int? ReadInt(string[] args, string name)
    {
        return int.TryParse(ReadValue(args, name), out var value) && value > 0 ? value : null;
    }
}
