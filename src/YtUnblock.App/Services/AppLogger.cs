using System.Text;

namespace YtUnblock.App.Services;

/// <summary>
/// Minimal thread-safe file logger, no third-party dependencies.
/// Keeps one writer per log file open, flushes after every line, rotates the
/// file when it reaches the size limit and throttles repeated lines.
/// </summary>
public sealed class AppLogger
{
    private const int MaxLogBytes = 5 * 1024 * 1024;
    private const int MaxLineChars = 4000;
    private const int MaxWinwsLineChars = 1000;
    private const int ThrottleWindowMs = 1000;

    private static readonly Lazy<AppLogger> LazyInstance = new(() => new AppLogger());
    private static readonly UTF8Encoding Utf8NoBom = new(encoderShouldEmitUTF8Identifier: false);

    private readonly object _gate = new();
    private readonly string _logDir;
    private readonly LogFile _appFile;
    private readonly LogFile _winwsFile;
    private string _lastKey = "";
    private long _lastAt;
    private int _suppressed;
    private string _lastWinwsKey = "";
    private long _lastWinwsAt;
    private int _winwsSuppressed;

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
        try
        {
            Directory.CreateDirectory(_logDir);
        }
        catch
        {
            // Logging must never crash the app.
        }

        _appFile = new LogFile(_logDir, "app-", MaxLogBytes, Utf8NoBom);
        _winwsFile = new LogFile(_logDir, "winws-", MaxLogBytes, Utf8NoBom);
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
            _appFile.WriteLine(line);
        }

        LineWritten?.Invoke(line);
    }

    /// <summary>Appends a line to the dedicated winws output log.</summary>
    public void WriteWinws(string stream, string line)
    {
        var normalized = Normalize(line, MaxWinwsLineChars);
        var key = stream + "|" + normalized;

        lock (_gate)
        {
            var now = Environment.TickCount64;
            if (string.Equals(key, _lastWinwsKey, StringComparison.Ordinal)
                && now - _lastWinwsAt < ThrottleWindowMs)
            {
                _winwsSuppressed++;
                return;
            }

            var repeat = _winwsSuppressed > 0 ? $" (повторено {_winwsSuppressed + 1} раз)" : "";
            _winwsSuppressed = 0;
            _lastWinwsKey = key;
            _lastWinwsAt = now;

            var text = $"{DateTime.Now:HH:mm:ss.fff} [{stream}] {normalized}{repeat}";
            _winwsFile.WriteLine(text);
        }
    }

    private void Write(string level, string message)
    {
        var normalized = Normalize(message, MaxLineChars);
        var key = level + "|" + normalized;
        string line;

        lock (_gate)
        {
            var now = Environment.TickCount64;
            if (string.Equals(key, _lastKey, StringComparison.Ordinal)
                && now - _lastAt < ThrottleWindowMs)
            {
                _suppressed++;
                return;
            }

            var repeat = _suppressed > 0 ? $" (повторено {_suppressed + 1} раз)" : "";
            _suppressed = 0;
            _lastKey = key;
            _lastAt = now;

            line = $"{DateTime.Now:yyyy-MM-dd HH:mm:ss.fff} [{level}] {normalized}{repeat}";
            _appFile.WriteLine(line);
        }

        LineWritten?.Invoke(line);
    }

    private static string Normalize(string text, int maxChars)
    {
        if (string.IsNullOrEmpty(text))
        {
            return "";
        }

        text = text.Replace("\r", " ").Replace("\n", " ").Trim();
        return text.Length <= maxChars ? text : text[..maxChars] + "...";
    }

    /// <summary>One daily append-only file with a size cap and .1 rotation.</summary>
    private sealed class LogFile
    {
        private readonly string _directory;
        private readonly string _prefix;
        private readonly long _maxBytes;
        private readonly Encoding _encoding;
        private StreamWriter? _writer;
        private string _path = "";
        private long _length;
        private string _rotateSkippedPath = "";

        public LogFile(string directory, string prefix, long maxBytes, Encoding encoding)
        {
            _directory = directory;
            _prefix = prefix;
            _maxBytes = maxBytes;
            _encoding = encoding;
        }

        public void WriteLine(string line)
        {
            try
            {
                var path = Path.Combine(_directory, $"{_prefix}{DateTime.Now:yyyy-MM-dd}.log");
                if (_writer is null || !string.Equals(_path, path, StringComparison.OrdinalIgnoreCase))
                {
                    Close();
                    Open(path);
                }

                if (_writer is null)
                {
                    return;
                }

                var text = line + Environment.NewLine;
                var bytes = _encoding.GetByteCount(text);
                if (_length > 0
                    && _length + bytes > _maxBytes
                    && !string.Equals(_rotateSkippedPath, path, StringComparison.OrdinalIgnoreCase))
                {
                    if (!Rotate(path))
                    {
                        _rotateSkippedPath = path;
                    }
                }

                if (_writer is null)
                {
                    return;
                }

                _writer.Write(text);
                _writer.Flush();
                _length += bytes;
            }
            catch
            {
                Close();
            }
        }

        private void Open(string path)
        {
            try
            {
                Directory.CreateDirectory(_directory);
                var stream = new FileStream(
                    path,
                    FileMode.Append,
                    FileAccess.Write,
                    FileShare.ReadWrite | FileShare.Delete,
                    4096,
                    FileOptions.SequentialScan);
                _writer = new StreamWriter(stream, _encoding) { AutoFlush = false };
                _path = path;
                _length = stream.Length;
            }
            catch
            {
                Close();
            }
        }

        private bool Rotate(string path)
        {
            Close();
            try
            {
                File.Move(path, path + ".1", overwrite: true);
                Open(path);
                return _writer is not null;
            }
            catch
            {
                Open(path);
                return false;
            }
        }

        private void Close()
        {
            try
            {
                _writer?.Flush();
                _writer?.Dispose();
            }
            catch
            {
                // ignored
            }

            _writer = null;
            _length = 0;
        }
    }
}
