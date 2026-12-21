using System.Text;

namespace YtUnblock.Service;

/// <summary>
/// Minimal thread-safe file logger. Runs as SYSTEM and must never throw:
/// a broken log file is not a reason to stop the bypass.
/// </summary>
public sealed class ServiceLogger
{
    private static readonly UTF8Encoding Utf8WithBom = new(encoderShouldEmitUTF8Identifier: true);
    private readonly object _gate = new();
    private readonly string _logDir;
    private bool _enabled = true;

    public ServiceLogger(string logDir)
    {
        _logDir = logDir;
        try
        {
            Directory.CreateDirectory(_logDir);
        }
        catch
        {
            _enabled = false;
        }
    }

    public string LogDirectory => _logDir;

    public string ServiceLogPath => Path.Combine(_logDir, $"service-{DateTime.Now:yyyy-MM-dd}.log");

    public string WinwsLogPath => Path.Combine(_logDir, $"winws-{DateTime.Now:yyyy-MM-dd}.log");

    public void Info(string message) => Write("INFO", message);

    public void Warn(string message) => Write("WARN", message);

    public void Error(string message, Exception? ex = null) =>
        Write("ERROR", ex is null ? message : $"{message} | {ex.GetType().Name}: {ex.Message}");

    public void Winws(string stream, string line)
    {
        if (!_enabled)
        {
            return;
        }

        var text = $"{DateTime.Now:HH:mm:ss.fff} [{stream}] {Trim(line)}{Environment.NewLine}";
        lock (_gate)
        {
            try
            {
                File.AppendAllText(WinwsLogPath, text, Utf8WithBom);
            }
            catch
            {
                // Logging must never crash the service.
            }
        }
    }

    private void Write(string level, string message)
    {
        if (!_enabled)
        {
            return;
        }

        var line = $"{DateTime.Now:yyyy-MM-dd HH:mm:ss.fff} [{level}] {Trim(message)}{Environment.NewLine}";
        lock (_gate)
        {
            try
            {
                File.AppendAllText(ServiceLogPath, line, Utf8WithBom);
            }
            catch
            {
                // Logging must never crash the service.
            }
        }
    }

    private static string Trim(string text)
    {
        text = text.Replace("\r", " ").Replace("\n", " ").Trim();
        return text.Length <= 2000 ? text : text[..2000] + "...";
    }
}
