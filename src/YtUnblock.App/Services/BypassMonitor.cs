using System.Net;

namespace YtUnblock.App.Services;

public enum MonitorState
{
    Starting,
    Healthy,
    Failing,
    Switching,
    Retuning,
    NetworkChanged,
    Paused,
    Off
}

public sealed record MonitorSnapshot(
    MonitorState State,
    string Label,
    string Detail,
    int Failures,
    string Network);

/// <summary>
/// Watches the bypass every 30 s through the local proxy. Two failed checks in a
/// row switch to the next ranked strategy, three on the same strategy (or an
/// exhausted ranking) trigger a full autotune. The loop is paused while autotune
/// runs and while the bypass is off, and a changed network fingerprint retunes.
/// Only state changes are logged; a stable bypass produces no log lines.
/// </summary>
public sealed class BypassMonitor : IDisposable
{
    private const string PreviewUrl = "https://i.ytimg.com/vi/aqz-KE-bpKQ/maxresdefault.jpg";
    private const int SwitchAfterFailures = 2;
    private const int RetuneAfterFailures = 3;
    private const int MaxSwitchesPerEpisode = 3;

    private readonly AppLogger _log;
    private readonly Func<int?> _proxyPort;
    private readonly Func<bool> _isBypassOn;
    private readonly Func<bool> _isBusy;
    private readonly Func<NetworkIdentity> _readNetwork;
    private readonly Func<CancellationToken, Task<bool>> _switchToNext;
    private readonly Func<NetworkIdentity, CancellationToken, Task> _retune;
    private readonly TimeSpan _interval;

    private CancellationTokenSource? _cts;
    private Task? _loop;
    private int _failures;
    private int _switchesInEpisode;
    private string _networkFingerprint = "";
    private MonitorState _lastState = (MonitorState)(-1);
    private string _lastDetail = "";
    private bool _disposed;

    public BypassMonitor(
        AppLogger log,
        Func<int?> proxyPort,
        Func<bool> isBypassOn,
        Func<bool> isBusy,
        Func<NetworkIdentity> readNetwork,
        Func<CancellationToken, Task<bool>> switchToNext,
        Func<NetworkIdentity, CancellationToken, Task> retune,
        TimeSpan? interval = null)
    {
        _log = log;
        _proxyPort = proxyPort;
        _isBypassOn = isBypassOn;
        _isBusy = isBusy;
        _readNetwork = readNetwork;
        _switchToNext = switchToNext;
        _retune = retune;
        _interval = interval ?? TimeSpan.FromSeconds(30);
    }

    public MonitorSnapshot Snapshot { get; private set; } =
        new(MonitorState.Off, "Мониторинг выключен", "Обход не запущен", 0, "");

    public event EventHandler<MonitorSnapshot>? SnapshotChanged;

    public void Start()
    {
        if (_disposed || _loop is not null)
        {
            return;
        }

        _cts = new CancellationTokenSource();
        _loop = Task.Run(() => RunAsync(_cts.Token));
        _log.Info($"MONITOR | started | probe every {_interval.TotalSeconds:0} s");
    }

    public async Task StopAsync()
    {
        var cts = _cts;
        var loop = _loop;
        _cts = null;
        _loop = null;

        if (cts is null)
        {
            return;
        }

        cts.Cancel();
        if (loop is not null)
        {
            try
            {
                await loop.ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                // normal shutdown
            }
        }

        cts.Dispose();
        _log.Info("MONITOR | stopped");
    }

    /// <summary>A manual bypass start/stop or a finished autotune resets the episode.</summary>
    public void ResetEpisode()
    {
        _failures = 0;
        _switchesInEpisode = 0;
    }

    private async Task RunAsync(CancellationToken ct)
    {
        try
        {
            // Give the service/winws a moment after startup.
            await Task.Delay(TimeSpan.FromSeconds(3), ct).ConfigureAwait(false);
            SetState(MonitorState.Starting, "Проверяю обход", "Первая проверка после запуска", 0);

            while (!ct.IsCancellationRequested)
            {
                try
                {
                    await TickAsync(ct).ConfigureAwait(false);
                }
                catch (OperationCanceledException) when (ct.IsCancellationRequested)
                {
                    break;
                }
                catch (Exception ex)
                {
                    _log.Warn($"MONITOR | tick failed: {ex.GetType().Name}: {ex.Message}");
                }

                await Task.Delay(_interval, ct).ConfigureAwait(false);
            }
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            // normal shutdown
        }
    }

    private async Task TickAsync(CancellationToken ct)
    {
        if (!_isBypassOn())
        {
            _failures = 0;
            _switchesInEpisode = 0;
            SetState(MonitorState.Off, "Мониторинг на паузе", "Обход выключен", 0);
            return;
        }

        if (_isBusy())
        {
            SetState(MonitorState.Paused, "Мониторинг на паузе", "Идёт автоподбор", _failures);
            return;
        }

        var network = _readNetwork();
        if (string.IsNullOrWhiteSpace(network.Fingerprint))
        {
            SetState(MonitorState.Paused, "Мониторинг на паузе", "Не удалось определить сеть", _failures);
            return;
        }

        if (_networkFingerprint.Length == 0)
        {
            _networkFingerprint = network.Fingerprint;
            _log.Info($"MONITOR | network baseline | {network.Label} | {network.Fingerprint}");
        }
        else if (!string.Equals(_networkFingerprint, network.Fingerprint, StringComparison.OrdinalIgnoreCase))
        {
            var previous = _networkFingerprint;
            _networkFingerprint = network.Fingerprint;
            _failures = 0;
            _switchesInEpisode = 0;
            _log.Info($"MONITOR | network changed | {previous} -> {network.Fingerprint} | {network.Label} | retuning");
            SetState(
                MonitorState.NetworkChanged,
                "Сменилась сеть",
                $"{network.Label}: подбираю обход заново",
                0,
                network.Fingerprint);

            await _retune(network, ct).ConfigureAwait(false);
            SetState(
                MonitorState.Starting,
                "Сеть изменилась",
                "Профиль обновлён, проверяю обход",
                0,
                network.Fingerprint);
            return;
        }

        var port = _proxyPort();
        if (port is null)
        {
            SetState(MonitorState.Paused, "Мониторинг на паузе", "Локальный прокси не запущен", _failures);
            return;
        }

        var (ok, failure) = await ProbeAsync(port.Value, ct).ConfigureAwait(false);
        if (ok)
        {
            if (_failures > 0)
            {
                _log.Info($"MONITOR | recovered | {_failures} failure(s) cleared | {network.Label}");
            }

            _failures = 0;
            _switchesInEpisode = 0;
            SetState(
                MonitorState.Healthy,
                "Обход работает",
                $"Проверка раз в {_interval.TotalSeconds:0} с · {network.Label}",
                0);
            return;
        }

        _failures++;
        if (_failures == 1)
        {
            _log.Info($"MONITOR | probe failed 1/{RetuneAfterFailures} | {failure} | {network.Label}");
            SetState(
                MonitorState.Failing,
                "Проверка не прошла",
                "Повторю через 30 с",
                1);
            return;
        }

        if (_failures >= SwitchAfterFailures
            && _switchesInEpisode < MaxSwitchesPerEpisode
            && _failures < RetuneAfterFailures)
        {
            _log.Info($"MONITOR | {_failures} failures in a row | switching to the next ranked strategy");
            SetState(MonitorState.Switching, "Переключаю обход", "Пробую следующую стратегию", _failures);

            if (await _switchToNext(ct).ConfigureAwait(false))
            {
                _switchesInEpisode++;
                _failures = 0;
                _log.Info($"MONITOR | switched | switch {_switchesInEpisode}/{MaxSwitchesPerEpisode} in this episode");
                SetState(MonitorState.Switching, "Переключил обход", "Проверю через 30 с", 0);
                return;
            }

            _log.Info("MONITOR | no more ranked strategies, waiting for the third check");
            return;
        }

        if (_failures >= RetuneAfterFailures)
        {
            _log.Info($"MONITOR | {_failures} failures on the current strategy | full autotune");
            SetState(MonitorState.Retuning, "Подбираю заново", "Ни одна проверка не прошла", _failures);
            _failures = 0;
            _switchesInEpisode = 0;
            await _retune(network, ct).ConfigureAwait(false);
            SetState(MonitorState.Starting, "Подбор завершён", "Проверяю обход", 0);
        }
    }

    private async Task<(bool Ok, string Failure)> ProbeAsync(int proxyPort, CancellationToken ct)
    {
        try
        {
            using var handler = new SocketsHttpHandler
            {
                Proxy = new WebProxy($"http://127.0.0.1:{proxyPort}"),
                UseProxy = true,
                ConnectTimeout = TimeSpan.FromSeconds(5),
                PooledConnectionLifetime = TimeSpan.FromMinutes(1),
                AutomaticDecompression = DecompressionMethods.All
            };

            using var client = new HttpClient(handler)
            {
                Timeout = TimeSpan.FromSeconds(5)
            };

            using var probeCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            probeCts.CancelAfter(TimeSpan.FromSeconds(5));

            var url = $"{PreviewUrl}?ytub=monitor-{DateTime.UtcNow.Ticks}";
            using var request = new HttpRequestMessage(HttpMethod.Head, url);
            using var response = await client.SendAsync(
                request,
                HttpCompletionOption.ResponseHeadersRead,
                probeCts.Token).ConfigureAwait(false);

            if (response.StatusCode == HttpStatusCode.OK)
            {
                return (true, "");
            }

            return (false, $"HTTP {(int)response.StatusCode}");
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch (OperationCanceledException)
        {
            return (false, "таймаут 5 с");
        }
        catch (Exception ex)
        {
            return (false, ex.GetType().Name);
        }
    }

    private void SetState(
        MonitorState state,
        string label,
        string detail,
        int failures,
        string? networkFingerprint = null)
    {
        var fingerprint = networkFingerprint ?? _networkFingerprint;
        Snapshot = new MonitorSnapshot(state, label, detail, failures, fingerprint);

        if (state != _lastState || !string.Equals(detail, _lastDetail, StringComparison.Ordinal))
        {
            _log.Info($"MONITOR | {state} | {label} | {detail}");
            _lastState = state;
            _lastDetail = detail;
        }

        SnapshotChanged?.Invoke(this, Snapshot);
    }

    public void Dispose()
    {
        if (_disposed)
        {
            return;
        }

        _disposed = true;
        try
        {
            _cts?.Cancel();
            _cts?.Dispose();
        }
        catch
        {
            // ignored
        }

        _cts = null;
    }
}
