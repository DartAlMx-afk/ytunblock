using System.Diagnostics;
using System.Net;
using System.Net.Http.Headers;
using System.Text.RegularExpressions;

namespace YtUnblock.App.Services;

public sealed record VideoSpeedResult(bool Ok, double MBps, string Detail);

/// <summary>
/// Measures a 2 MB googlevideo segment through the same proxy as the bypass under
/// test. Preview images are CDN-limited and must not rank strategies (BUG-16);
/// this probe is best-effort: when YouTube returns no directly playable URL the
/// caller falls back to preview speed and marks the source accordingly.
/// </summary>
public static class VideoSpeedProbe
{
    private const string WatchUrl = "https://www.youtube.com/watch?v=aqz-KE-bpKQ&hl=en";
    private const int SegmentBytes = 2 * 1024 * 1024;
    private const int MaxPageBytes = 4 * 1024 * 1024;

    // The Android client still ships progressive MP4 URLs; the web page only
    // exposes SABR/UMP streams, which cannot be measured with a byte range.
    private const string AndroidUserAgent =
        "com.google.android.youtube/19.09.37 (Linux; U; Android 11) gzip";

    private static readonly Regex GooglevideoUrl = new(
        @"https?://[^""\\\s]+?googlevideo\.com/videoplayback[^""\\\s]*",
        RegexOptions.Compiled | RegexOptions.IgnoreCase);

    public static async Task<VideoSpeedResult> MeasureAsync(
        HttpClient client,
        AppLogger log,
        CancellationToken ct)
    {
        try
        {
            using var pageCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            pageCts.CancelAfter(TimeSpan.FromSeconds(8));

            using var pageRequest = new HttpRequestMessage(
                HttpMethod.Get,
                $"{WatchUrl}&ytub={DateTime.UtcNow.Ticks}");
            pageRequest.Headers.TryAddWithoutValidation("User-Agent", AndroidUserAgent);

            using var page = await client.SendAsync(
                pageRequest,
                HttpCompletionOption.ResponseHeadersRead,
                pageCts.Token).ConfigureAwait(false);

            if (!page.IsSuccessStatusCode)
            {
                return new VideoSpeedResult(false, 0, $"watch-страница ответила {(int)page.StatusCode}");
            }

            await using var stream = await page.Content.ReadAsStreamAsync(pageCts.Token).ConfigureAwait(false);
            var html = await ReadTextLimitedAsync(stream, MaxPageBytes, pageCts.Token).ConfigureAwait(false);

            // JSON escapes & and / in some responses.
            html = html
                .Replace("\\u0026", "&", StringComparison.OrdinalIgnoreCase)
                .Replace("\\u003d", "=", StringComparison.OrdinalIgnoreCase)
                .Replace("\\/", "/", StringComparison.Ordinal);

            var candidates = GooglevideoUrl.Matches(html)
                .Select(m => m.Value)
                .Where(u => !u.Contains("mime=audio", StringComparison.OrdinalIgnoreCase))
                .ToList();

            // signatureCipher URLs need JavaScript descrambling and answer 403 as-is.
            var url = candidates.FirstOrDefault(u => u.Contains("sig=", StringComparison.Ordinal))
                      ?? candidates.FirstOrDefault(u => u.Contains("lsig=", StringComparison.Ordinal));

            if (string.IsNullOrWhiteSpace(url))
            {
                return new VideoSpeedResult(
                    false,
                    0,
                    candidates.Count == 0
                        ? "в watch-странице нет ссылки googlevideo"
                        : "только signatureCipher-ссылки без sig");
            }

            using var segmentCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            segmentCts.CancelAfter(TimeSpan.FromSeconds(12));

            using var request = new HttpRequestMessage(HttpMethod.Get, url);
            request.Headers.Range = new RangeHeaderValue(0, SegmentBytes - 1);
            request.Headers.TryAddWithoutValidation("User-Agent", AndroidUserAgent);
            request.Headers.TryAddWithoutValidation("Referer", "https://www.youtube.com/");

            var sw = Stopwatch.StartNew();
            using var response = await client.SendAsync(
                request,
                HttpCompletionOption.ResponseHeadersRead,
                segmentCts.Token).ConfigureAwait(false);

            if (response.StatusCode is not (HttpStatusCode.OK or HttpStatusCode.PartialContent))
            {
                return new VideoSpeedResult(false, 0, $"сегмент ответил {(int)response.StatusCode}");
            }

            await using var body = await response.Content.ReadAsStreamAsync(segmentCts.Token).ConfigureAwait(false);
            var buffer = new byte[81920];
            long total = 0;
            int read;
            while (total < SegmentBytes
                   && (read = await body.ReadAsync(buffer, segmentCts.Token).ConfigureAwait(false)) > 0)
            {
                total += read;
            }

            sw.Stop();
            if (total < 256 * 1024 || sw.Elapsed.TotalSeconds <= 0)
            {
                return new VideoSpeedResult(false, 0, $"сегмент слишком короткий ({total} B)");
            }

            var mbps = total / sw.Elapsed.TotalSeconds / 1_000_000d;
            return new VideoSpeedResult(true, mbps, $"googlevideo {total / 1024} КБ");
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch (OperationCanceledException)
        {
            return new VideoSpeedResult(false, 0, "замер сегмента не уложился в таймаут");
        }
        catch (Exception ex)
        {
            log.Info($"Video speed probe failed: {ex.GetType().Name}");
            return new VideoSpeedResult(false, 0, $"ошибка замера: {ex.GetType().Name}");
        }
    }

    private static async Task<string> ReadTextLimitedAsync(Stream stream, int limit, CancellationToken ct)
    {
        using var memory = new MemoryStream();
        var buffer = new byte[81920];
        int read;
        while (memory.Length < limit
               && (read = await stream.ReadAsync(buffer, ct).ConfigureAwait(false)) > 0)
        {
            memory.Write(buffer, 0, Math.Min(read, limit - (int)memory.Length));
        }

        return System.Text.Encoding.UTF8.GetString(memory.GetBuffer(), 0, (int)memory.Length);
    }
}
