using System.Text;

namespace YtUnblock.App.Services;

/// <summary>Minimal thread-safe file logger, no third-party dependencies.</summary>
public sealed class AppLogger
{
    private static readonly Lazy<AppLogger> LazyInstance = new(() => new AppLogger());
    private readonly object _gate = new();
    private readonly string _logDir;

    public static AppLogger Instance => LazyInstance.Value;

    public event Action<string>? LineWritten;

    public string LogDirectory => _logDir;

    private AppLogger()
    {
        // YTUNBLOCK_LOG_DIR lets a console test host write its own log instead of
        // mixing test traffic into the installed app's log.
        var custom = Environment.GetEnvironmentVariable("YTUNBLOCK_LOG_DIR");
        _logDir = !string.IsNullOrWhiteSpace(custom)
            ? custom
            : Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                "YtUnblock",
                "logs");
        Directory.CreateDirectory(_logDir);
    }

    public string AppLogPath =>
        Path.Combine(_logDir, $"app-{DateTime.Now:yyyy-MM-dd}.log");

    public string WinwsLogPath =>
        Path.Combine(_logDir, $"winws-{DateTime.Now:yyyy-MM-dd}.log");

    public void Info(string message) => Write("INFO", message);

    public void Warn(string message) => Write("WARN", message);

    public void Error(string message, Exception? ex = null) =>
        Write("ERROR", ex is null ? message : $"{message} | {ex.GetType().Name}: {ex.Message}");

    public void WriteRaw(string line)
    {
        lock (_gate)
        {
            try
            {
                File.AppendAllText(AppLogPath, line + Environment.NewLine, Encoding.UTF8);
            }
            catch
            {
                // Logging must never crash the app.
            }
        }

        LineWritten?.Invoke(line);
    }

    /// <summary>Appends a line to the dedicated winws output log.</summary>
    public void WriteWinws(string stream, string line)
    {
        var text = $"{DateTime.Now:HH:mm:ss.fff} [{stream}] {line}{Environment.NewLine}";
        lock (_gate)
        {
            try
            {
                File.AppendAllText(WinwsLogPath, text, Encoding.UTF8);
            }
            catch
            {
                // ignored
            }
        }
    }

    private void Write(string level, string message)
    {
        WriteRaw($"{DateTime.Now:yyyy-MM-dd HH:mm:ss.fff} [{level}] {message}");
    }
}
