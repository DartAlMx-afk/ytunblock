using System.Net;
using System.Net.Sockets;
using System.Text;
using YtUnblock.App.Models;

namespace YtUnblock.App.Services;

/// <summary>
/// Loopback HTTP server for the local player. Only files that are already in the
/// download index are served, and only when they live under the downloads folder.
/// Range requests are supported so &lt;video&gt; can seek.
/// </summary>
public sealed class LocalMediaServer : IDisposable
{
    private const int RequestTimeoutSeconds = 15;
    private const int MaxHeaderLineChars = 8192;
    private const int MaxHeaderLines = 100;
    private const int MaxRequestHeaderBytes = 32 * 1024;

    private readonly AppLogger _log;
    private readonly Func<string, DownloadItem?> _resolve;
    private readonly string _root;
    private readonly CancellationTokenSource _cts = new();
    private TcpListener? _listener;
    private Task? _acceptLoop;
    private bool _disposed;

    public LocalMediaServer(AppLogger log, Func<string, DownloadItem?> resolve, string downloadsRoot)
    {
        _log = log;
        _resolve = resolve;
        _root = Path.GetFullPath(downloadsRoot);
    }

    /// <summary>Loopback port; valid once <see cref="Start"/> returned.</summary>
    public int Port { get; private set; }

    public bool IsRunning => _listener is not null;

    public void Start()
    {
        ObjectDisposedException.ThrowIf(_disposed, this);
        if (_listener is not null)
        {
            return;
        }

        var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Server.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ExclusiveAddressUse, true);
        listener.Start(backlog: 32);
        _listener = listener;
        Port = ((IPEndPoint)listener.LocalEndpoint).Port;
        _acceptLoop = Task.Run(() => AcceptLoopAsync(listener, _cts.Token));
        _log.Info($"Local media server: http://127.0.0.1:{Port}");
    }

    public string PlayerUrl(string id) =>
        $"http://127.0.0.1:{Port}/player?id={Uri.EscapeDataString(id)}";

    public void Dispose()
    {
        if (_disposed)
        {
            return;
        }

        _disposed = true;
        try
        {
            _cts.Cancel();
        }
        catch (ObjectDisposedException)
        {
            // ignored
        }

        try
        {
            _listener?.Stop();
        }
        catch (Exception ex)
        {
            _log.Warn($"Local media server stop failed: {ex.Message}");
        }

        _listener = null;
        _cts.Dispose();
    }

    private async Task AcceptLoopAsync(TcpListener listener, CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            TcpClient client;
            try
            {
                client = await listener.AcceptTcpClientAsync(ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (ObjectDisposedException)
            {
                break;
            }
            catch (Exception ex)
            {
                if (ct.IsCancellationRequested)
                {
                    break;
                }

                _log.Warn($"Local media accept failed: {ex.Message}");
                continue;
            }

            _ = Task.Run(() => HandleClientAsync(client, ct), CancellationToken.None);
        }
    }

    private async Task HandleClientAsync(TcpClient client, CancellationToken ct)
    {
        using (client)
        {
            client.ReceiveTimeout = 15000;
            client.SendTimeout = 30000;

            NetworkStream? stream = null;
            try
            {
                stream = client.GetStream();
                using var reader = new StreamReader(stream, Encoding.ASCII, false, 2048, leaveOpen: true);
                var lines = new LineReader(reader, MaxHeaderLineChars);

                // The header read has its own 15 s budget; the body stream below
                // uses the server token so long media downloads are not cut off.
                using var requestCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                requestCts.CancelAfter(TimeSpan.FromSeconds(RequestTimeoutSeconds));

                var requestLineResult = await lines.ReadLineAsync(requestCts.Token).ConfigureAwait(false);
                if (requestLineResult.Status == LineReadStatus.TooLong)
                {
                    await WriteTextAsync(
                        stream,
                        431,
                        "Request Header Fields Too Large",
                        "text/plain; charset=utf-8",
                        "Request line too long",
                        ct).ConfigureAwait(false);
                    return;
                }

                if (requestLineResult.Status == LineReadStatus.Eof
                    || string.IsNullOrWhiteSpace(requestLineResult.Line))
                {
                    return;
                }

                var requestLine = requestLineResult.Line;
                var parts = requestLine.Split(' ', StringSplitOptions.RemoveEmptyEntries);
                if (parts.Length < 2)
                {
                    await WriteTextAsync(stream, 400, "Bad Request", "text/plain; charset=utf-8", "Bad request", ct)
                        .ConfigureAwait(false);
                    return;
                }

                var method = parts[0].ToUpperInvariant();
                var target = parts[1];
                var rangeHeader = "";
                var totalHeaderChars = requestLine.Length + 2;
                var headerLines = 0;

                while (true)
                {
                    if (totalHeaderChars >= MaxRequestHeaderBytes || headerLines >= MaxHeaderLines)
                    {
                        await WriteTextAsync(
                            stream,
                            431,
                            "Request Header Fields Too Large",
                            "text/plain; charset=utf-8",
                            "Too many headers",
                            ct).ConfigureAwait(false);
                        return;
                    }

                    var headerResult = await lines.ReadLineAsync(requestCts.Token).ConfigureAwait(false);
                    if (headerResult.Status == LineReadStatus.TooLong)
                    {
                        await WriteTextAsync(
                            stream,
                            431,
                            "Request Header Fields Too Large",
                            "text/plain; charset=utf-8",
                            "Header line too long",
                            ct).ConfigureAwait(false);
                        return;
                    }

                    if (headerResult.Status == LineReadStatus.Eof)
                    {
                        break;
                    }

                    var headerLine = headerResult.Line;
                    if (headerLine.Length == 0)
                    {
                        break;
                    }

                    headerLines++;
                    totalHeaderChars += headerLine.Length + 2;
                    if (totalHeaderChars > MaxRequestHeaderBytes)
                    {
                        await WriteTextAsync(
                            stream,
                            431,
                            "Request Header Fields Too Large",
                            "text/plain; charset=utf-8",
                            "Headers too large",
                            ct).ConfigureAwait(false);
                        return;
                    }

                    if (headerLine.StartsWith("Range:", StringComparison.OrdinalIgnoreCase))
                    {
                        rangeHeader = headerLine["Range:".Length..].Trim();
                    }
                }

                if (method is not ("GET" or "HEAD"))
                {
                    await WriteTextAsync(stream, 405, "Method Not Allowed", "text/plain; charset=utf-8", "Method not allowed", ct)
                        .ConfigureAwait(false);
                    return;
                }

                if (!Uri.TryCreate("http://127.0.0.1" + target, UriKind.Absolute, out var uri))
                {
                    await WriteTextAsync(stream, 400, "Bad Request", "text/plain; charset=utf-8", "Bad request", ct)
                        .ConfigureAwait(false);
                    return;
                }

                var query = ParseQuery(uri.Query);
                var id = query.TryGetValue("id", out var value) ? value : "";

                if (string.Equals(uri.AbsolutePath, "/player", StringComparison.Ordinal))
                {
                    await ServePlayerAsync(stream, id, method == "HEAD", ct).ConfigureAwait(false);
                    return;
                }

                if (string.Equals(uri.AbsolutePath, "/media", StringComparison.Ordinal))
                {
                    await ServeMediaAsync(stream, id, rangeHeader, method == "HEAD", ct).ConfigureAwait(false);
                    return;
                }

                await WriteTextAsync(stream, 404, "Not Found", "text/plain; charset=utf-8", "Not found", ct)
                    .ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (!ct.IsCancellationRequested)
            {
                // Request headers were not completed within the read timeout.
                if (stream is not null)
                {
                    try
                    {
                        using var shortCts = new CancellationTokenSource(TimeSpan.FromSeconds(2));
                        await WriteTextAsync(
                            stream,
                            408,
                            "Request Timeout",
                            "text/plain; charset=utf-8",
                            "Request timeout",
                            shortCts.Token).ConfigureAwait(false);
                    }
                    catch
                    {
                        // The client is already gone.
                    }
                }
            }
            catch (OperationCanceledException)
            {
                // app is shutting down
            }
            catch (Exception ex)
            {
                _log.Warn($"Local media request failed: {ex.GetType().Name}: {ex.Message}");
            }
        }
    }

    private enum LineReadStatus
    {
        Ok,
        Eof,
        TooLong
    }

    /// <summary>Reads CRLF/LF lines with a hard per-line character cap.</summary>
    private sealed class LineReader(StreamReader reader, int maxLineChars)
    {
        private readonly char[] _buffer = new char[1024];
        private int _pos;
        private int _length;

        public async Task<(LineReadStatus Status, string Line)> ReadLineAsync(CancellationToken ct)
        {
            var line = new StringBuilder();

            while (true)
            {
                if (_pos >= _length)
                {
                    _length = await reader.ReadAsync(_buffer.AsMemory(), ct).ConfigureAwait(false);
                    _pos = 0;
                    if (_length <= 0)
                    {
                        return line.Length == 0
                            ? (LineReadStatus.Eof, "")
                            : (LineReadStatus.Ok, line.ToString());
                    }
                }

                while (_pos < _length)
                {
                    var c = _buffer[_pos++];
                    if (c == '\n')
                    {
                        if (line.Length > 0 && line[^1] == '\r')
                        {
                            line.Length--;
                        }

                        return (LineReadStatus.Ok, line.ToString());
                    }

                    if (line.Length >= maxLineChars)
                    {
                        return (LineReadStatus.TooLong, "");
                    }

                    line.Append(c);
                }
            }
        }
    }

    private async Task ServePlayerAsync(NetworkStream stream, string id, bool headOnly, CancellationToken ct)
    {
        var item = string.IsNullOrWhiteSpace(id) ? null : _resolve(id);
        if (item is null || !IsServable(item))
        {
            await WriteTextAsync(stream, 404, "Not Found", "text/plain; charset=utf-8", "Видео не найдено", ct)
                .ConfigureAwait(false);
            return;
        }

        var title = WebUtility.HtmlEncode(string.IsNullOrWhiteSpace(item.Title) ? "Видео" : item.Title);
        var channel = WebUtility.HtmlEncode(string.IsNullOrWhiteSpace(item.Channel) ? "YouTube" : item.Channel);
        var size = DownloadService.FormatBytes(item.Bytes);
        var mediaUrl = "/media?id=" + Uri.EscapeDataString(item.Id);
        var watchUrl = "https://www.youtube.com/watch?v=" + Uri.EscapeDataString(item.VideoId);

        var html = $$"""
            <!doctype html>
            <html lang="ru">
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1">
              <title>{{title}} — YtUnblock</title>
              <style>
                :root { color-scheme: dark; }
                * { box-sizing: border-box; }
                html, body { margin: 0; height: 100%; background: #0f0f0f; color: #f1f1f1; }
                body {
                  display: flex; flex-direction: column;
                  font-family: Roboto, "Segoe UI", Arial, sans-serif;
                }
                header {
                  display: flex; align-items: center; gap: 12px;
                  min-height: 56px; padding: 0 16px 0 20px;
                  border-bottom: 1px solid #272727;
                }
                .logo {
                  width: 26px; height: 18px; flex: 0 0 26px;
                  display: grid; place-items: center;
                  background: #ff0000; border-radius: 5px; color: #fff;
                  font-size: 9px; font-weight: 700;
                }
                .brand { font-size: 15px; font-weight: 500; white-space: nowrap; }
                .offline {
                  padding: 4px 9px; border: 1px solid #33503e; border-radius: 999px;
                  color: #b9d8c4; font-size: 11px; white-space: nowrap;
                }
                .spacer { flex: 1 1 auto; }
                .close {
                  height: 36px; padding: 0 16px;
                  border: 0; border-radius: 18px;
                  background: #272727; color: #f1f1f1;
                  font: inherit; font-size: 13px; cursor: pointer;
                }
                .close:hover { background: #3a3a3a; }
                .close:focus-visible { outline: 2px solid #3ea6ff; outline-offset: 2px; }
                main {
                  flex: 1 1 auto; min-height: 0;
                  display: flex; flex-direction: column; align-items: center;
                  padding: 22px 20px 28px;
                }
                .stage {
                  width: min(1180px, 100%);
                  max-height: 100%;
                  display: flex; align-items: center; justify-content: center;
                }
                video {
                  width: 100%; max-height: calc(100vh - 190px);
                  background: #000; border-radius: 12px;
                  outline: none;
                }
                .meta { width: min(1180px, 100%); margin-top: 16px; }
                h1 { margin: 0; font-size: 18px; line-height: 24px; font-weight: 500; }
                .sub { margin-top: 6px; font-size: 12.5px; color: #aaa; }
                .sub a { color: #3ea6ff; text-decoration: none; }
                .sub a:hover { text-decoration: underline; }
              </style>
            </head>
            <body>
              <header>
                <span class="logo">▶</span>
                <span class="brand">YtUnblock</span>
                <span class="offline">Локальный файл · без интернета</span>
                <span class="spacer"></span>
                <button class="close" id="close" type="button">Закрыть</button>
              </header>
              <main>
                <div class="stage">
                  <video id="player" controls autoplay playsinline preload="metadata" src="{{mediaUrl}}"></video>
                </div>
                <div class="meta">
                  <h1>{{title}}</h1>
                  <div class="sub">
                    {{channel}} · {{item.Quality}}p · {{size}} ·
                    <a href="{{watchUrl}}">Открыть на YouTube</a>
                  </div>
                </div>
              </main>
              <script>
                (function () {
                  var close = document.getElementById('close');
                  close.addEventListener('click', function () {
                    if (history.length > 1) {
                      history.back();
                    } else {
                      location.href = '{{watchUrl}}';
                    }
                  });
                  document.addEventListener('keydown', function (event) {
                    if (event.key === 'Escape') {
                      close.click();
                    }
                  });
                })();
              </script>
            </body>
            </html>
            """;

        await WriteTextAsync(stream, 200, "OK", "text/html; charset=utf-8", html, ct, headOnly)
            .ConfigureAwait(false);
    }

    private async Task ServeMediaAsync(
        NetworkStream stream,
        string id,
        string rangeHeader,
        bool headOnly,
        CancellationToken ct)
    {
        var item = string.IsNullOrWhiteSpace(id) ? null : _resolve(id);
        if (item is null || !IsServable(item))
        {
            await WriteTextAsync(stream, 404, "Not Found", "text/plain; charset=utf-8", "Видео не найдено", ct)
                .ConfigureAwait(false);
            return;
        }

        var fullPath = Path.GetFullPath(item.FilePath);
        if (!IsInsideRoot(fullPath))
        {
            _log.Warn($"Local media refused a path outside downloads: {fullPath}");
            await WriteTextAsync(stream, 403, "Forbidden", "text/plain; charset=utf-8", "Forbidden", ct)
                .ConfigureAwait(false);
            return;
        }

        await using var file = new FileStream(
            fullPath,
            FileMode.Open,
            FileAccess.Read,
            FileShare.Read,
            64 * 1024,
            useAsync: true);

        var total = file.Length;
        var range = ParseRange(rangeHeader, total);
        if (range is null)
        {
            await WriteTextAsync(
                stream,
                416,
                "Range Not Satisfiable",
                "text/plain; charset=utf-8",
                "Range not satisfiable",
                ct).ConfigureAwait(false);
            return;
        }

        var start = range.Value.Start;
        var end = range.Value.End;
        var length = end - start + 1;

        var header = new StringBuilder();
        header.Append(range.Value.Partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
        header.Append("Content-Type: video/mp4\r\n");
        header.Append($"Content-Length: {length}\r\n");
        header.Append("Accept-Ranges: bytes\r\n");
        header.Append("Cache-Control: no-store\r\n");
        header.Append("Connection: close\r\n");
        if (range.Value.Partial)
        {
            header.Append($"Content-Range: bytes {start}-{end}/{total}\r\n");
        }

        header.Append("\r\n");

        var headerBytes = Encoding.ASCII.GetBytes(header.ToString());
        await stream.WriteAsync(headerBytes, ct).ConfigureAwait(false);

        if (headOnly)
        {
            return;
        }

        file.Seek(start, SeekOrigin.Begin);
        var buffer = new byte[64 * 1024];
        var remaining = length;
        while (remaining > 0)
        {
            var toRead = (int)Math.Min(buffer.Length, remaining);
            var read = await file.ReadAsync(buffer.AsMemory(0, toRead), ct).ConfigureAwait(false);
            if (read <= 0)
            {
                break;
            }

            await stream.WriteAsync(buffer.AsMemory(0, read), ct).ConfigureAwait(false);
            remaining -= read;
        }
    }

    private static async Task WriteTextAsync(
        NetworkStream stream,
        int status,
        string reason,
        string contentType,
        string text,
        CancellationToken ct,
        bool headOnly = false)
    {
        var body = Encoding.UTF8.GetBytes(text);
        var header = $"HTTP/1.1 {status} {reason}\r\n" +
                     $"Content-Type: {contentType}\r\n" +
                     $"Content-Length: {body.Length}\r\n" +
                     "Cache-Control: no-store\r\n" +
                     "Connection: close\r\n\r\n";
        await stream.WriteAsync(Encoding.ASCII.GetBytes(header), ct).ConfigureAwait(false);
        if (!headOnly)
        {
            await stream.WriteAsync(body, ct).ConfigureAwait(false);
        }
    }

    private bool IsServable(DownloadItem item)
    {
        if (item.Status != DownloadItem.StatusReady)
        {
            return false;
        }

        return !string.IsNullOrWhiteSpace(item.FilePath) && File.Exists(item.FilePath);
    }

    private bool IsInsideRoot(string fullPath)
    {
        var root = _root.EndsWith(Path.DirectorySeparatorChar)
            ? _root
            : _root + Path.DirectorySeparatorChar;
        return fullPath.StartsWith(root, StringComparison.OrdinalIgnoreCase);
    }

    private static (long Start, long End, bool Partial)? ParseRange(string header, long total)
    {
        if (total <= 0)
        {
            return null;
        }

        if (string.IsNullOrWhiteSpace(header)
            || !header.StartsWith("bytes=", StringComparison.OrdinalIgnoreCase))
        {
            return (0, total - 1, false);
        }

        var spec = header["bytes=".Length..].Split(',')[0].Trim();
        var dash = spec.IndexOf('-');
        if (dash < 0)
        {
            return null;
        }

        var startText = spec[..dash].Trim();
        var endText = spec[(dash + 1)..].Trim();

        long start;
        long end;

        if (startText.Length == 0)
        {
            // suffix range: bytes=-500 means the last 500 bytes
            if (!long.TryParse(endText, out var suffix) || suffix <= 0)
            {
                return null;
            }

            start = Math.Max(0, total - suffix);
            end = total - 1;
        }
        else
        {
            if (!long.TryParse(startText, out start) || start < 0 || start >= total)
            {
                return null;
            }

            if (endText.Length == 0 || !long.TryParse(endText, out end))
            {
                end = total - 1;
            }

            end = Math.Min(end, total - 1);
            if (end < start)
            {
                return null;
            }
        }

        return (start, end, true);
    }

    private static Dictionary<string, string> ParseQuery(string query)
    {
        var result = new Dictionary<string, string>(StringComparer.Ordinal);
        if (string.IsNullOrWhiteSpace(query))
        {
            return result;
        }

        foreach (var part in query.TrimStart('?').Split('&', StringSplitOptions.RemoveEmptyEntries))
        {
            var index = part.IndexOf('=');
            var key = index >= 0 ? part[..index] : part;
            var value = index >= 0 ? part[(index + 1)..] : "";
            try
            {
                result[Uri.UnescapeDataString(key)] = Uri.UnescapeDataString(value);
            }
            catch
            {
                // skip malformed pairs
            }
        }

        return result;
    }
}
