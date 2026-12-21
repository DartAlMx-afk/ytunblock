using System.Text;

namespace YtUnblock.Service;

/// <summary>
/// Minimal thread-safe file logger. Runs as SYSTEM and must never throw:
/// a broken log file is not a reason to stop the bypass. Keeps one writer per
/// file open, flushes after every line, rotates at the size cap and throttles
/// repeated lines.
/// </summary>
public sealed class ServiceLogger
{
    private const int MaxLogBytes = 5 * 1024 * 1024;
    private const int MaxLineChars = 2000;
    private const int MaxWinwsLineChars = 1000;
    private const int ThrottleWindowMs = 1000;

    private static readonly UTF8Encoding Utf8WithBom = new(encoderShouldEmitUTF8Identifier: true);
    private readonly object _gate = new();
    private readonly string _logDir;
    private readonly LogFile _serviceFile;
    private readonly LogFile _winwsFile;
    private string _lastKey = "";
    private long _lastAt;
    private int _suppressed;
    private string _lastWinwsKey = "";
    private long _lastWinwsAt;
    private int _winwsSuppressed;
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

        _serviceFile = new LogFile(_logDir, "service-", MaxLogBytes, Utf8WithBom);
        _winwsFile = new LogFile(_logDir, "winws-", MaxLogBytes, Utf8WithBom);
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
        if (!_enabled)
        {
            return;
        }

        var normalized = Normalize(message, MaxLineChars);
        var key = level + "|" + normalized;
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

            var line = $"{DateTime.Now:yyyy-MM-dd HH:mm:ss.fff} [{level}] {normalized}{repeat}";
            _serviceFile.WriteLine(line);
        }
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
