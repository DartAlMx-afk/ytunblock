using System.Diagnostics;
using System.Globalization;
using System.Text;
using System.Text.RegularExpressions;

namespace YtUnblock.App.Services;

/// <summary>
/// BUG-16: the direct googlevideo range request answers 403 (SABR/UMP), so the
/// autotune tries one honest alternative: let yt-dlp fetch a small progressive
/// stream through the same proxy for at most three seconds and read its speed.
/// When even that fails the caller keeps <c>videoSpeed = null</c> and ranks by
/// the number of successful probes instead of inventing a number.
/// </summary>
public static class AutotuneVideoProbe
{
    private const string WatchUrl = "https://www.youtube.com/watch?v=aqz-KE-bpKQ";

    private static readonly Regex SpeedRegex = new(
        @"at\s+(?<speed>[\d.]+)\s*(?<unit>KiB|MiB|GiB|B)/s",
        RegexOptions.Compiled | RegexOptions.IgnoreCase);

    public static async Task<VideoSpeedResult> MeasureAsync(
        int proxyPort,
        AppLogger log,
        CancellationToken ct,
        TimeSpan? budget = null)
    {
        var ytDlp = ToolLocator.FindYtDlp();
        if (ytDlp is null)
        {
            return new VideoSpeedResult(false, 0, "yt-dlp не найден");
        }

        var startInfo = new ProcessStartInfo
        {
            FileName = ytDlp,
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            StandardOutputEncoding = Encoding.UTF8,
            StandardErrorEncoding = Encoding.UTF8
        };

        startInfo.ArgumentList.Add("--proxy");
        startInfo.ArgumentList.Add($"http://127.0.0.1:{proxyPort}");
        var jsRuntime = DownloadService.FindJavaScriptRuntime(ytDlp);
        if (jsRuntime is not null)
        {
            startInfo.ArgumentList.Add("--js-runtimes");
            startInfo.ArgumentList.Add(jsRuntime);
        }
        startInfo.ArgumentList.Add("-f");
        startInfo.ArgumentList.Add("b[height<=720]");
        // No --max-filesize here: yt-dlp aborts with "File is larger than
        // max-filesize" before downloading a single byte, which broke the probe.
        // The download is bounded by the three-second budget and discarded to NUL.
        startInfo.ArgumentList.Add("--no-playlist");
        startInfo.ArgumentList.Add("--no-part");
        startInfo.ArgumentList.Add("--newline");
        startInfo.ArgumentList.Add("-o");
        startInfo.ArgumentList.Add("NUL");
        startInfo.ArgumentList.Add(WatchUrl);

        var timeout = budget ?? TimeSpan.FromSeconds(3);
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        cts.CancelAfter(timeout);

        var lines = new List<string>();
        var gate = new object();
        Process? process = null;

        try
        {
            process = new Process { StartInfo = startInfo };
            if (!process.Start())
            {
                return new VideoSpeedResult(false, 0, "не удалось запустить yt-dlp");
            }

            void Collect(string? line)
            {
                if (string.IsNullOrWhiteSpace(line))
                {
                    return;
                }

                lock (gate)
                {
                    lines.Add(line);
                    if (lines.Count > 400)
                    {
                        lines.RemoveAt(0);
                    }
                }
            }

            var stdout = ReadLinesAsync(process.StandardOutput, Collect);
            var stderr = ReadLinesAsync(process.StandardError, Collect);

            try
            {
                await process.WaitForExitAsync(cts.Token).ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (!ct.IsCancellationRequested)
            {
                // The three-second budget expired; the last progress line still
                // has a usable speed. The child is killed in finally.
            }

            try
            {
                await Task.WhenAll(stdout, stderr).WaitAsync(TimeSpan.FromSeconds(1)).ConfigureAwait(false);
            }
            catch
            {
                // best effort
            }

            List<string> snapshot;
            lock (gate)
            {
                snapshot = lines.ToList();
            }

            var speed = snapshot
                .Select(line => SpeedRegex.Match(line))
                .Where(match => match.Success)
                .Select(match => ParseSpeed(match.Groups["speed"].Value, match.Groups["unit"].Value))
                .Where(value => value > 0)
                .DefaultIfEmpty(0)
                .Last();

            if (speed <= 0)
            {
                var error = snapshot.FirstOrDefault(line =>
                    line.Contains("ERROR:", StringComparison.OrdinalIgnoreCase));
                return new VideoSpeedResult(
                    false,
                    0,
                    error is null
                        ? "yt-dlp не отдал скорость за 3 с"
                        : Trim(error, 160));
            }

            log.Info($"Autotune video probe (yt-dlp): {speed:0.00} MB/s through proxy {proxyPort}");
            return new VideoSpeedResult(true, speed, $"yt-dlp 720p · {speed:0.0} МБ/с");
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception ex)
        {
            log.Info($"Autotune yt-dlp video probe failed: {ex.GetType().Name}");
            return new VideoSpeedResult(false, 0, $"ошибка yt-dlp: {ex.GetType().Name}");
        }
        finally
        {
            if (process is not null)
            {
                try
                {
                    if (!process.HasExited)
                    {
                        process.Kill(entireProcessTree: true);
                        process.WaitForExit(1500);
                    }
                }
                catch
                {
                    // already gone
                }

                process.Dispose();
            }
        }
    }

    private static async Task ReadLinesAsync(StreamReader reader, Action<string?> collect)
    {
        try
        {
            while (true)
            {
                var line = await reader.ReadLineAsync().ConfigureAwait(false);
                if (line is null)
                {
                    break;
                }

                collect(line);
            }
        }
        catch
        {
            // the process may be killed while a line is being read
        }
    }

    private static double ParseSpeed(string number, string unit)
    {
        if (!double.TryParse(number, NumberStyles.Float, CultureInfo.InvariantCulture, out var value))
        {
            return 0;
        }

        return unit.ToUpperInvariant() switch
        {
            "KIB" => value * 1024 / 1_000_000d,
            "MIB" => value * 1024 * 1024 / 1_000_000d,
            "GIB" => value * 1024 * 1024 * 1024 / 1_000_000d,
            _ => value / 1_000_000d
        };
    }

    private static string Trim(string value, int max)
    {
        var text = value.Replace("\r", " ").Replace("\n", " ").Trim();
        return text.Length <= max ? text : text[..max];
    }
}
