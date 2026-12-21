using System.Diagnostics;
using System.Globalization;
using System.Net;
using YtUnblock.App.Models;

namespace YtUnblock.App.Services;

public enum ProbeStepState
{
    Pending,
    Running,
    Ok,
    Failed,
    Skipped
}

/// <summary>One row of the autotune screen.</summary>
public sealed record AutotuneStepProgress(
    int Index,
    ProbeStepState State,
    string? Detail = null,
    double? SpeedMBps = null,
    int? Successes = null);

public sealed record AutotuneOutcome(
    bool Found,
    Strategy? Best,
    double SpeedMBps,
    int Successes,
    string Message);

/// <summary>
/// Guided autotune: starts each catalog strategy through the service, screens it
/// with three preview requests through the local proxy, measures a full download,
/// then scores by speed (primary) and successes (secondary).
///
/// The winner is left running. Cancellation restores the strategy that was active
/// before the run, so the user never ends up with a dead bypass after "Отмена".
/// </summary>
public sealed class AutotuneService
{
    private const string PreviewUrl = "https://i.ytimg.com/vi/aqz-KE-bpKQ/maxresdefault.jpg";
    private const string HomeUrl = "https://www.youtube.com/";
    private const int PreviewMinimumBytes = 20 * 1024;
    private const int HomeMinimumBytes = 50 * 1024;
    private const int QuickAttempts = 3;
    private const int QuickRequired = 2;
    private static readonly TimeSpan StrategyBudget = TimeSpan.FromSeconds(45);
    private static readonly TimeSpan TotalBudget = TimeSpan.FromMinutes(8);

    private readonly AppLogger _log;
    private readonly WinwsController _winws;
    private readonly AutotuneProfileStore _profiles;
    private readonly Action? _resetEndpointHealth;

    public AutotuneService(
        AppLogger log,
        WinwsController winws,
        AutotuneProfileStore profiles,
        Action? resetEndpointHealth = null)
    {
        _log = log;
        _winws = winws;
        _profiles = profiles;
        _resetEndpointHealth = resetEndpointHealth;
    }

    /// <summary>Cancel without restoring the previous strategy (used on app exit).</summary>
    public bool RestoreOnCancel { get; set; } = true;

    /// <summary>Hash prefix of assets/strategies.json; a changed catalog invalidates saved profiles.</summary>
    public static string CatalogVersion()
    {
        try
        {
            var path = Path.Combine(AppContext.BaseDirectory, "assets", "strategies.json");
            if (!File.Exists(path))
            {
                return "none";
            }

            var hash = System.Security.Cryptography.SHA256.HashData(File.ReadAllBytes(path));
            return Convert.ToHexString(hash)[..8].ToLowerInvariant();
        }
        catch
        {
            return "none";
        }
    }

    public async Task<AutotuneOutcome> RunAsync(
        IReadOnlyList<Strategy> strategies,
        AppSettings baseSettings,
        int proxyPort,
        NetworkIdentity network,
        IProgress<AutotuneStepProgress> progress,
        CancellationToken ct)
    {
        var foreign = _winws.FindForeignInstances();
        if (foreign.Count > 0)
        {
            var names = string.Join(", ", foreign.Select(p => $"{p.ProcessName} PID {p.Id}"));
            foreach (var process in foreign)
            {
                process.Dispose();
            }

            const string message =
                "Сейчас обход уже запущен другим процессом. Остановите его вручную и повторите подбор.";
            _log.Warn($"Autotune blocked by foreign process: {names}");
            return new AutotuneOutcome(false, null, 0, 0, message);
        }

        var wasOn = _winws.Status is WinwsStatus.On or WinwsStatus.Starting;
        var original = baseSettings.Clone();
        if (wasOn)
        {
            await _winws.StopAsync().ConfigureAwait(false);
        }

        (Strategy Strategy, double Mbps, int Successes, bool HasVideo)? best = null;
        var results = new List<AutotuneResult>();
        var startedAt = Stopwatch.StartNew();
        var cancelled = false;
        var timedOut = false;

        using var total = CancellationTokenSource.CreateLinkedTokenSource(ct);
        total.CancelAfter(TotalBudget);

        try
        {
            for (var index = 0; index < strategies.Count; index++)
            {
                if (ct.IsCancellationRequested)
                {
                    throw new OperationCanceledException(ct);
                }

                if (total.IsCancellationRequested)
                {
                    timedOut = true;
                    break;
                }

                var strategy = strategies[index];

                if (strategy.IsKnownBad)
                {
                    progress.Report(new AutotuneStepProgress(
                        index,
                        ProbeStepState.Skipped,
                        "известно, что не работает"));
                    _log.Info($"AUTOTUNE | {strategy.Id} | skipped NO_TRAFFIC | 0/3 | 0.00 MB/s | SKIP");
                    results.Add(new AutotuneResult
                    {
                        StrategyId = strategy.Id,
                        StrategyName = strategy.Name,
                        Ok = false,
                        Detail = "пропущена: NO_TRAFFIC",
                        MeasuredAt = DateTimeOffset.Now
                    });
                    continue;
                }

                if (TotalBudget - startedAt.Elapsed < TimeSpan.FromSeconds(10))
                {
                    timedOut = true;
                    progress.Report(new AutotuneStepProgress(index, ProbeStepState.Skipped, "время вышло"));
                    results.Add(new AutotuneResult
                    {
                        StrategyId = strategy.Id,
                        StrategyName = strategy.Name,
                        Ok = false,
                        Detail = "пропущена: время вышло",
                        MeasuredAt = DateTimeOffset.Now
                    });
                    continue;
                }

                progress.Report(new AutotuneStepProgress(index, ProbeStepState.Running));

                using var perStrategy = CancellationTokenSource.CreateLinkedTokenSource(total.Token);
                perStrategy.CancelAfter(StrategyBudget);

                var candidate = baseSettings.Clone();
                candidate.StrategyId = strategy.Id;
                candidate.StrategyArgs = strategy.Args;

                try
                {
                    try
                    {
                        await _winws.StartAsync(candidate, perStrategy.Token).ConfigureAwait(false);
                    }
                    catch (OperationCanceledException)
                    {
                        throw;
                    }
                    catch (Exception ex)
                    {
                        _log.Warn($"Autotune start failed for {strategy.Id}: {ex.Message}");
                    }

                    if (_winws.Status != WinwsStatus.On)
                    {
                        var reason = _winws.Status == WinwsStatus.Paused ? "обход остановлен" : "не запустилась";
                        _log.Info($"AUTOTUNE | {strategy.Id} | {reason} | 0/3 | 0.00 MB/s | FAIL");
                        progress.Report(new AutotuneStepProgress(index, ProbeStepState.Failed, reason));
                        results.Add(FailedResult(strategy, reason));
                        await SafeStopAsync().ConfigureAwait(false);
                        continue;
                    }

                    // Nodes marked dead under the previous strategy must not poison this check.
                    _resetEndpointHealth?.Invoke();

                    var (ok, successes, mbps, videoMbps, speedSource, detail) = await EvaluateAsync(proxyPort, perStrategy.Token)
                        .ConfigureAwait(false);

                    _log.Info(
                        $"AUTOTUNE | {strategy.Id} | {successes}/{QuickAttempts} | {mbps:0.00} MB/s | " +
                        $"video {(videoMbps > 0 ? $"{videoMbps:0.00} MB/s" : "n/a")} | {(ok ? "OK" : "FAIL")} | {detail}");

                    var result = new AutotuneResult
                    {
                        StrategyId = strategy.Id,
                        StrategyName = strategy.Name,
                        Ok = ok,
                        Successes = successes,
                        PreviewMBps = Math.Round(mbps, 3),
                        VideoMBps = Math.Round(videoMbps, 3),
                        SpeedSource = speedSource,
                        Detail = detail,
                        MeasuredAt = DateTimeOffset.Now
                    };
                    results.Add(result);

                    if (!ok)
                    {
                        progress.Report(new AutotuneStepProgress(
                            index,
                            ProbeStepState.Failed,
                            detail,
                            mbps,
                            successes));
                        await SafeStopAsync().ConfigureAwait(false);
                        continue;
                    }

                    progress.Report(new AutotuneStepProgress(
                        index,
                        ProbeStepState.Ok,
                        detail,
                        videoMbps > 0 ? videoMbps : mbps,
                        successes));

                    if (best is null
                        || IsBetter(result, best.Value.Mbps, best.Value.Successes, best.Value.HasVideo))
                    {
                        best = (strategy, result.RankingSpeedMBps, successes, result.VideoMBps > 0);
                    }

                    await SafeStopAsync().ConfigureAwait(false);
                }
                catch (OperationCanceledException) when (ct.IsCancellationRequested)
                {
                    throw;
                }
                catch (OperationCanceledException) when (perStrategy.IsCancellationRequested && !total.IsCancellationRequested)
                {
                    // The 45 s per-strategy budget expired. This is a failed candidate,
                    // not a user cancellation: remember it and move on to the next one.
                    var reason = _winws.Status == WinwsStatus.On ? "таймаут проверки (45 с)" : "не запустилась (таймаут)";
                    _log.Info($"AUTOTUNE | {strategy.Id} | {reason} | 0/3 | 0.00 MB/s | FAIL");
                    progress.Report(new AutotuneStepProgress(index, ProbeStepState.Failed, reason));
                    results.Add(FailedResult(strategy, reason));
                    await SafeStopAsync().ConfigureAwait(false);
                    continue;
                }
                catch (OperationCanceledException)
                {
                    throw;
                }
                catch (Exception ex)
                {
                    _log.Warn($"Autotune strategy {strategy.Id} failed: {ex.GetType().Name}: {ex.Message}");
                    progress.Report(new AutotuneStepProgress(index, ProbeStepState.Failed, "ошибка проверки"));
                    results.Add(FailedResult(strategy, $"ошибка проверки: {ex.GetType().Name}"));
                    await SafeStopAsync().ConfigureAwait(false);
                    continue;
                }
            }
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            _log.Info("Autotune cancelled by user");
            cancelled = true;
        }
        catch (OperationCanceledException)
        {
            // Total budget expired (or an internal timeout surfaced): not a user cancel.
            _log.Warn("Autotune stopped: total time budget expired");
            timedOut = true;
        }
        finally
        {
            await SafeStopAsync().ConfigureAwait(false);
        }

        if (cancelled)
        {
            if (wasOn && RestoreOnCancel)
            {
                _resetEndpointHealth?.Invoke();
                await SafeStartAsync(original).ConfigureAwait(false);
            }

            throw new OperationCanceledException("Autotune was cancelled.");
        }

        if (best is null)
        {
            if (wasOn && RestoreOnCancel)
            {
                _resetEndpointHealth?.Invoke();
                await SafeStartAsync(original).ConfigureAwait(false);
            }

            return new AutotuneOutcome(
                false,
                null,
                0,
                0,
                timedOut
                    ? "Время автоподбора вышло — подходящий обход не найден. Попробуйте снова."
                    : "Ни один обход не открыл YouTube. Проверьте подключение и попробуйте снова.");
        }

        var winner = baseSettings.Clone();
        winner.StrategyId = best.Value.Strategy.Id;
        winner.StrategyArgs = best.Value.Strategy.Args;

        _resetEndpointHealth?.Invoke();
        await SafeStartAsync(winner).ConfigureAwait(false);

        if (_winws.Status != WinwsStatus.On)
        {
            _log.Warn(
                $"Autotune winner {best.Value.Strategy.Id} did not start: " +
                $"{_winws.Status} | {_winws.StatusDetail}. Profile is not saved.");
            if (wasOn && RestoreOnCancel)
            {
                _resetEndpointHealth?.Invoke();
                await SafeStartAsync(original).ConfigureAwait(false);
            }

            return new AutotuneOutcome(
                false,
                null,
                0,
                0,
                $"Лучшая стратегия «{best.Value.Strategy.Name}» не запустилась. Профиль не сохранён.");
        }

        var finalArgs = BypassArgumentBuilder.ApplyFilterToString(winner.StrategyArgs, winner.BypassFilter);
        var bestResult = results.FirstOrDefault(result =>
            string.Equals(result.StrategyId, best.Value.Strategy.Id, StringComparison.OrdinalIgnoreCase));
        var videoSpeed = bestResult is { VideoMBps: > 0 } ? bestResult.VideoMBps : (double?)null;

        _profiles.Save(new AutotuneProfile
        {
            Fingerprint = network.Fingerprint,
            Network = network.Label,
            StrategyId = best.Value.Strategy.Id,
            // BUG-17: store what winws actually received, not the template.
            StrategyArgs = finalArgs,
            TemplateArgs = best.Value.Strategy.Args,
            Filter = winner.BypassFilter,
            SpeedMBps = Math.Round(best.Value.Mbps, 2),
            VideoSpeed = videoSpeed is null ? null : Math.Round(videoSpeed.Value, 2),
            VideoSpeedNote = videoSpeed is null
                ? "Видеопоток не измерен: прямой googlevideo отвечает 403 (SABR), yt-dlp не дал скорость за 3 с. Ранжирование по числу успехов."
                : $"Замер видео через yt-dlp/720p: {videoSpeed.Value:0.00} МБ/с.",
            Successes = best.Value.Successes,
            MeasuredAt = DateTimeOffset.Now,
            CatalogVersion = CatalogVersion(),
            Results = results
        });

        _log.Info(
            $"Autotune winner: {best.Value.Strategy.Id} ({best.Value.Strategy.Name}), " +
            $"{best.Value.Mbps:0.00} MB/s, {best.Value.Successes}/3, network {network.Label} ({network.Fingerprint})");

        return new AutotuneOutcome(
            true,
            best.Value.Strategy,
            best.Value.Mbps,
            best.Value.Successes,
            $"Подошла «{best.Value.Strategy.Name}» — {best.Value.Mbps:0.0} МБ/с.");
    }

    /// <summary>
    /// Quick screen (3 requests, need 2), three preview downloads with the median
    /// as the speed reading, the YouTube home page as a real-page check, and a
    /// best-effort video segment for ranking (BUG-15/16). Everything goes through
    /// the local CONNECT proxy, so it uses exactly the bypass under test.
    /// </summary>
    private async Task<(bool Ok, int Successes, double Mbps, double VideoMbps, string SpeedSource, string Detail)> EvaluateAsync(
        int proxyPort,
        CancellationToken ct)
    {
        using var handler = new SocketsHttpHandler
        {
            Proxy = new WebProxy($"http://127.0.0.1:{proxyPort}"),
            UseProxy = true,
            ConnectTimeout = TimeSpan.FromSeconds(6),
            PooledConnectionLifetime = TimeSpan.FromMinutes(1),
            AutomaticDecompression = DecompressionMethods.All
        };

        using var client = new HttpClient(handler)
        {
            Timeout = TimeSpan.FromSeconds(20)
        };

        var successes = 0;

        for (var attempt = 0; attempt < QuickAttempts; attempt++)
        {
            ct.ThrowIfCancellationRequested();
            try
            {
                using var response = await client.GetAsync(
                    $"{PreviewUrl}?ytub={DateTime.UtcNow.Ticks}-{attempt}",
                    HttpCompletionOption.ResponseHeadersRead,
                    ct).ConfigureAwait(false);

                if (!response.IsSuccessStatusCode)
                {
                    continue;
                }

                await using var stream = await response.Content.ReadAsStreamAsync(ct).ConfigureAwait(false);
                var bytes = await CountBytesAsync(stream, PreviewMinimumBytes + 1, ct).ConfigureAwait(false);
                if (bytes > PreviewMinimumBytes)
                {
                    successes++;
                }
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                throw;
            }
            catch (Exception ex)
            {
                _log.Info($"Autotune preview attempt {attempt + 1} failed: {ex.GetType().Name}");
            }
        }

        if (successes < QuickRequired)
        {
            return (false, successes, 0, 0, "", $"нет трафика ({successes}/{QuickAttempts})");
        }

        // BUG-15: one download gives a noisy number and the winner changed
        // between runs. Three measurements + median make the choice stable.
        double mbps = 0;
        var samples = new List<double>();
        for (var sample = 0; sample < 3; sample++)
        {
            ct.ThrowIfCancellationRequested();
            try
            {
                var sw = Stopwatch.StartNew();
                using var response = await client.GetAsync(
                    $"{PreviewUrl}?ytub=measure-{DateTime.UtcNow.Ticks}-{sample}",
                    HttpCompletionOption.ResponseHeadersRead,
                    ct).ConfigureAwait(false);
                response.EnsureSuccessStatusCode();

                await using var stream = await response.Content.ReadAsStreamAsync(ct).ConfigureAwait(false);
                var buffer = new byte[81920];
                long total = 0;
                int read;
                while ((read = await stream.ReadAsync(buffer, ct).ConfigureAwait(false)) > 0)
                {
                    total += read;
                }

                sw.Stop();
                if (total > 0 && sw.Elapsed.TotalSeconds > 0)
                {
                    samples.Add(total / sw.Elapsed.TotalSeconds / 1_000_000d);
                }
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                throw;
            }
            catch (Exception ex)
            {
                _log.Info($"Autotune measurement {sample + 1} failed: {ex.GetType().Name}");
            }
        }

        if (samples.Count == 0)
        {
            _log.Info("Autotune measurement failed: no successful preview download");
            return (false, successes, 0, 0, "", "скачивание не удалось");
        }

        mbps = Median(samples);
        _log.Info(
            $"Autotune preview speed: median {mbps:0.00} MB/s from " +
            $"{string.Join(", ", samples.Select(value => value.ToString("0.00", CultureInfo.InvariantCulture)))}");

        try
        {
            using var response = await client.GetAsync(
                HomeUrl,
                HttpCompletionOption.ResponseHeadersRead,
                ct).ConfigureAwait(false);

            if (!response.IsSuccessStatusCode)
            {
                return (false, successes, mbps, 0, "", $"YouTube ответил {(int)response.StatusCode}");
            }

            await using var stream = await response.Content.ReadAsStreamAsync(ct).ConfigureAwait(false);
            var bytes = await CountBytesAsync(stream, HomeMinimumBytes + 1, ct).ConfigureAwait(false);
            if (bytes <= HomeMinimumBytes)
            {
                return (false, successes, mbps, 0, "", "страница YouTube не загрузилась");
            }
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception ex)
        {
            _log.Info($"Autotune home check failed: {ex.GetType().Name}");
            return (false, successes, mbps, 0, "", "страница YouTube не открылась");
        }

        // Ranking is only allowed on real video traffic (BUG-16). The direct
        // googlevideo URL usually answers 403 (SABR), so one fallback is tried:
        // a three-second progressive download through yt-dlp. If neither works,
        // the profile records videoSpeed=null and ranking uses successes only.
        var video = await VideoSpeedProbe.MeasureAsync(client, _log, ct).ConfigureAwait(false);
        if (!video.Ok)
        {
            _log.Info($"Autotune direct video probe failed: {video.Detail}; trying yt-dlp");
            video = await AutotuneVideoProbe.MeasureAsync(proxyPort, _log, ct).ConfigureAwait(false);
        }

        if (!video.Ok)
        {
            _log.Info($"Autotune ranking falls back to success count: {video.Detail}");
            return (true, successes, mbps, 0, "none",
                $"{successes}/{QuickAttempts} · {mbps:0.0} МБ/с (превью; видео не измерить: {video.Detail})");
        }

        return (true, successes, mbps, video.MBps, "video",
            $"{successes}/{QuickAttempts} · {video.MBps:0.0} МБ/с (видео)");
    }

    private static AutotuneResult FailedResult(Strategy strategy, string detail) => new()
    {
        StrategyId = strategy.Id,
        StrategyName = strategy.Name,
        Ok = false,
        Detail = detail,
        MeasuredAt = DateTimeOffset.Now
    };

    private static double Median(IReadOnlyList<double> values)
    {
        var sorted = values.OrderBy(value => value).ToList();
        if (sorted.Count == 0)
        {
            return 0;
        }

        var middle = sorted.Count / 2;
        return sorted.Count % 2 == 1
            ? sorted[middle]
            : (sorted[middle - 1] + sorted[middle]) / 2d;
    }

    /// <summary>
    /// A measured video segment always outranks a preview number (BUG-16). Inside
    /// the same source, a 5% gap is required to avoid re-picking on noise (BUG-15).
    /// </summary>
    private static bool IsBetter(AutotuneResult candidate, double bestMbps, int bestSuccesses, bool bestHasVideo)
    {
        var candidateHasVideo = candidate.VideoMBps > 0;
        if (candidateHasVideo != bestHasVideo)
        {
            return candidateHasVideo;
        }

        // Preview speed is a screening metric, not a ranking metric (BUG-16):
        // when no video segment was measured, only the success count decides.
        if (!candidateHasVideo)
        {
            return candidate.Successes > bestSuccesses;
        }

        if (candidate.RankingSpeedMBps > bestMbps * 1.05)
        {
            return true;
        }

        if (candidate.RankingSpeedMBps < bestMbps * 0.95)
        {
            return false;
        }

        return candidate.Successes > bestSuccesses;
    }

    private static async Task<long> CountBytesAsync(Stream stream, int limit, CancellationToken ct)
    {
        var buffer = new byte[16384];
        long total = 0;
        int read;
        while (total < limit && (read = await stream.ReadAsync(buffer, ct).ConfigureAwait(false)) > 0)
        {
            total += read;
        }

        return total;
    }

    private async Task SafeStopAsync()
    {
        try
        {
            // Always ask, even when the local status says "off": a cancelled start
            // may still be running inside the service.
            await _winws.StopAsync().ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            _log.Warn($"Autotune stop failed: {ex.GetType().Name}: {ex.Message}");
        }
    }

    private async Task SafeStartAsync(AppSettings settings)
    {
        await SafeStopAsync().ConfigureAwait(false);
        try
        {
            await _winws.StartAsync(settings).ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            _log.Warn($"Autotune restore/apply failed: {ex.GetType().Name}: {ex.Message}");
        }
    }
}
