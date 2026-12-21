using System.ComponentModel;
using System.Diagnostics;

namespace YtUnblock.Service;

public enum BypassState
{
    Stopped,
    Starting,
    Running,
    Error,
    Conflict
}

public readonly record struct BypassSnapshot(
    BypassState State,
    int Pid,
    string Message,
    string StrategyId,
    string StrategyArgs = "")
{
    public string StateText => State.ToString().ToLowerInvariant();
}

/// <summary>
/// Owns at most one winws.exe process started by the service (as SYSTEM).
/// The watchdog restarts a dead process at most N times per window and then
/// pauses; an explicit start resets the counter. Foreign instances are never
/// touched.
/// </summary>
public sealed class BypassHost : IDisposable
{
    private static readonly string[] ForeignProcessNames = ["winws", "goodbyedpi", "goodbyeDPI"];

    private readonly ServiceSettings _settings;
    private readonly ServiceLogger _log;
    private readonly SemaphoreSlim _gate = new(1, 1);
    private readonly object _sync = new();
    private readonly Queue<DateTime> _restartTimes = new();
    private readonly Queue<string> _stderrTail = new();
    private readonly CancellationTokenSource _lifetime = new();

    private Process? _process;
    private int _pid;
    private BypassState _state = BypassState.Stopped;
    private string _message = "Обход выключен";
    private CancellationTokenSource? _startCts;
    private List<string>? _runArgs;
    private string _runStrategyId = "";
    private string _runStrategyArgs = "";
    private long _generation;
    private bool _watchdogPaused;
    private Task? _watchdog;
    private bool _disposed;

    public BypassHost(ServiceSettings settings, ServiceLogger log)
    {
        _settings = settings;
        _log = log;
    }

    public BypassSnapshot Snapshot()
    {
        lock (_sync)
        {
            return new BypassSnapshot(_state, _pid, _message, _runStrategyId, _runStrategyArgs);
        }
    }

    /// <summary>Invalidates every in-flight start/watchdog transition.</summary>
    private long NextGeneration()
    {
        lock (_sync)
        {
            return ++_generation;
        }
    }

    private bool IsGenerationCurrent(long generation)
    {
        lock (_sync)
        {
            return _generation == generation;
        }
    }

    /// <summary>Updates state only if no newer start/stop/watchdog transition superseded it.</summary>
    private void SetStateIfCurrent(long generation, BypassState state, string message)
    {
        var changed = false;
        lock (_sync)
        {
            if (_generation != generation)
            {
                return;
            }

            changed = _state != state || _message != message;
            _state = state;
            _message = message;
        }

        if (changed)
        {
            _log.Info($"State -> {state.ToString().ToLowerInvariant()}: {message}");
        }
    }

    /// <summary>Called once by the Windows service. Starts the watchdog and the first winws.</summary>
    public async Task StartServiceAsync(CancellationToken ct)
    {
        StartWatchdog();

        var settingsError = _settings.Validate();
        if (!string.IsNullOrEmpty(settingsError))
        {
            _log.Error($"Service settings are invalid: {settingsError}");
            SetState(BypassState.Error, settingsError);
            return;
        }

        _log.Info($"winws: {_settings.WinwsPath}");
        _log.Info($"bin: {_settings.BinDir}");
        _log.Info($"hostlist: {_settings.HostList}");
        _log.Info($"strategy: {_settings.StrategyId}");

        await RequestStartAsync(null, null, ct).ConfigureAwait(false);

        // SCM allows ~30 s. The pipe is already serving status while winws starts.
        var deadline = DateTime.UtcNow.AddSeconds(20);
        while (DateTime.UtcNow < deadline && !ct.IsCancellationRequested)
        {
            if (Snapshot().State != BypassState.Starting)
            {
                break;
            }

            try
            {
                await Task.Delay(250, ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                break;
            }
        }

        var snapshot = Snapshot();
        _log.Info($"Initial bypass state: {snapshot.StateText} {snapshot.Message}");
    }

    /// <summary>
    /// Accepts an explicit start. Returns immediately with "starting";
    /// the caller polls status. Paths always come from service-settings.json;
    /// the app may only choose a strategy id and its argument template.
    /// </summary>
    public async Task<BypassSnapshot> RequestStartAsync(
        string? strategyId,
        string? strategyArgs,
        CancellationToken ct = default)
    {
        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            var settingsError = _settings.Validate();
            if (!string.IsNullOrEmpty(settingsError))
            {
                var errorGeneration = NextGeneration();
                SetStateIfCurrent(errorGeneration, BypassState.Error, settingsError);
                return Snapshot();
            }

            List<string> tokens;
            string selectedId;
            try
            {
                tokens = BuildArguments(strategyArgs);
                selectedId = string.IsNullOrWhiteSpace(strategyId) ? _settings.StrategyId : strategyId.Trim();
            }
            catch (Exception ex)
            {
                _log.Error("Failed to build winws arguments", ex);
                var errorGeneration = NextGeneration();
                SetStateIfCurrent(errorGeneration, BypassState.Error, ex.Message);
                return Snapshot();
            }

            var current = Snapshot();
            var process = GetProcess();
            var isAlive = IsAlive(process);
            var sameRequest = false;
            lock (_sync)
            {
                sameRequest = string.Equals(_runStrategyId, selectedId, StringComparison.OrdinalIgnoreCase)
                    && _runArgs is not null
                    && _runArgs.SequenceEqual(tokens, StringComparer.Ordinal);
            }

            if (isAlive
                && sameRequest
                && current.State is BypassState.Running or BypassState.Starting)
            {
                return current;
            }

            // A new request supersedes an in-flight start and replaces a running
            // process when the strategy id or the argument line differs.
            try
            {
                _startCts?.Cancel();
            }
            catch (ObjectDisposedException)
            {
                // ignored
            }

            if (process is not null)
            {
                if (isAlive)
                {
                    _log.Info($"winws: restarting for strategy {selectedId}");
                }

                StopProcess(process);
            }

            _watchdogPaused = false;
            _restartTimes.Clear();

            var generation = NextGeneration();
            lock (_sync)
            {
                _runArgs = tokens;
                _runStrategyId = selectedId;
                _runStrategyArgs = string.IsNullOrWhiteSpace(strategyArgs) ? _settings.StrategyArgs : strategyArgs;
            }

            _startCts?.Dispose();
            _startCts = CancellationTokenSource.CreateLinkedTokenSource(_lifetime.Token);
            var token = _startCts.Token;

            SetStateIfCurrent(generation, BypassState.Starting, "Запуск обхода...");
            _ = Task.Run(
                () => RunStartAsync(tokens, selectedId, isRestart: false, generation, token),
                CancellationToken.None);

            return Snapshot();
        }
        finally
        {
            _gate.Release();
        }
    }

    public async Task<BypassSnapshot> StopAsync(CancellationToken ct = default)
    {
        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            try
            {
                _startCts?.Cancel();
            }
            catch (ObjectDisposedException)
            {
                // ignored
            }

            var generation = NextGeneration();
            var process = GetProcess();
            if (process is not null)
            {
                StopProcess(process);
            }

            SetStateIfCurrent(generation, BypassState.Stopped, "Обход выключен");
            _log.Info("winws stopped by request");
            return Snapshot();
        }
        finally
        {
            _gate.Release();
        }
    }

    private void StartWatchdog()
    {
        if (_watchdog is not null)
        {
            return;
        }

        _watchdog = Task.Run(() => WatchdogLoopAsync(_lifetime.Token), CancellationToken.None);
        _log.Info($"Watchdog started, interval {Math.Clamp(_settings.WatchdogIntervalSeconds, 1, 60)} s");
    }

    private async Task WatchdogLoopAsync(CancellationToken ct)
    {
        var interval = TimeSpan.FromSeconds(Math.Clamp(_settings.WatchdogIntervalSeconds, 1, 60));

        while (!ct.IsCancellationRequested)
        {
            try
            {
                await Task.Delay(interval, ct).ConfigureAwait(false);
                await CheckOnceAsync(ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                break;
            }
            catch (Exception ex)
            {
                _log.Error("Watchdog tick failed", ex);
            }
        }
    }

    private async Task CheckOnceAsync(CancellationToken ct)
    {
        Process? dead = null;

        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            if (Snapshot().State is not (BypassState.Running or BypassState.Starting))
            {
                return;
            }

            var process = GetProcess();
            if (process is null)
            {
                return;
            }

            if (IsAlive(process))
            {
                return;
            }

            dead = process;
            int pid;
            int exitCode = 0;
            try
            {
                pid = process.Id;
                exitCode = process.ExitCode;
            }
            catch
            {
                pid = 0;
            }

            ClearProcess(process);
            var generation = NextGeneration();
            var hint = LastStderrHint();
            _log.Warn($"winws PID {pid} exited unexpectedly (exit code {exitCode}). {hint}");

            if (_watchdogPaused)
            {
                SetStateIfCurrent(generation, BypassState.Error, "Автоперезапуск приостановлен. Нажмите «Попробовать снова», чтобы запустить обход ещё раз.");
                return;
            }

            PruneRestarts();
            var max = Math.Max(1, _settings.MaxRestartsPerWindow);
            if (_restartTimes.Count >= max)
            {
                _watchdogPaused = true;
                var window = Math.Max(1, _settings.RestartWindowMinutes);
                var message =
                    $"winws падает повторно ({_restartTimes.Count} перезапусков за {window} мин). " +
                    "Автоперезапуск приостановлен.";
                _log.Error(message);
                SetStateIfCurrent(generation, BypassState.Error, message);
                return;
            }

            List<string>? args;
            string strategyId;
            lock (_sync)
            {
                args = _runArgs is null ? null : new List<string>(_runArgs);
                strategyId = _runStrategyId;
            }

            if (args is null)
            {
                SetStateIfCurrent(generation, BypassState.Error, "Нет сохранённых аргументов для перезапуска.");
                return;
            }

            _restartTimes.Enqueue(DateTime.UtcNow);

            try
            {
                _startCts?.Cancel();
            }
            catch (ObjectDisposedException)
            {
                // ignored
            }

            _startCts?.Dispose();
            _startCts = CancellationTokenSource.CreateLinkedTokenSource(_lifetime.Token);
            var token = _startCts.Token;

            SetStateIfCurrent(generation, BypassState.Starting, $"Перезапуск winws ({_restartTimes.Count}/{max})...");
            _log.Info($"Watchdog restart {_restartTimes.Count}/{max} scheduled for strategy {strategyId}");
            _ = Task.Run(
                () => RunStartAsync(args, strategyId, isRestart: true, generation, token),
                CancellationToken.None);
        }
        finally
        {
            _gate.Release();
            dead?.Dispose();
        }
    }

    private async Task RunStartAsync(
        IReadOnlyList<string> tokens,
        string strategyId,
        bool isRestart,
        long generation,
        CancellationToken ct)
    {
        try
        {
            if (ct.IsCancellationRequested || !IsGenerationCurrent(generation))
            {
                return;
            }

            var foreign = FindForeignInstances();
            if (foreign.Count > 0)
            {
                var names = string.Join(", ", foreign.Select(p => $"{p.ProcessName} PID {p.Id}"));
                foreach (var foreignProcess in foreign)
                {
                    foreignProcess.Dispose();
                }

                if (ct.IsCancellationRequested || !IsGenerationCurrent(generation))
                {
                    return;
                }

                const string message =
                    "Обнаружен чужой процесс winws/goodbyedpi. Остановите его вручную — служба не трогает чужие процессы.";
                _log.Warn($"Start blocked by foreign process: {names}");
                SetStateIfCurrent(generation, BypassState.Conflict, message);
                return;
            }

            lock (_sync)
            {
                if (_generation != generation || _state != BypassState.Starting)
                {
                    return;
                }

                _message = "Проверка аргументов (--dry-run)...";
            }

            // winws needs the WinDivert driver; a service record stuck in "marked for
            // deletion" makes every start fail with 1072 (BUG-10).
            try
            {
                WindivertService.EnsureReady(_log);
            }
            catch (Exception ex)
            {
                _log.Warn($"windivert preflight failed: {ex.GetType().Name}: {ex.Message}");
            }

            _log.Info($"winws dry-run: \"{_settings.WinwsPath}\" {string.Join(' ', tokens)} --dry-run");
            var dryRun = await RunDryRunAsync(tokens, ct).ConfigureAwait(false);
            if (!dryRun.Ok)
            {
                if (!ct.IsCancellationRequested && IsGenerationCurrent(generation))
                {
                    _log.Error($"winws dry-run failed: {dryRun.Message}");
                    SetStateIfCurrent(generation, BypassState.Error, dryRun.Message);
                }

                return;
            }

            _log.Info($"winws dry-run OK: {dryRun.Message}");

            if (ct.IsCancellationRequested || !IsGenerationCurrent(generation))
            {
                return;
            }

            Process? process = null;
            await _gate.WaitAsync(ct).ConfigureAwait(false);
            try
            {
                if (ct.IsCancellationRequested)
                {
                    return;
                }

                lock (_sync)
                {
                    if (_generation != generation || _state != BypassState.Starting)
                    {
                        return;
                    }

                    _message = "Запуск winws...";
                }

                if (!TryStartProcess(tokens, out process, out var error))
                {
                    _log.Error($"winws start failed: {error}");
                    SetStateIfCurrent(generation, BypassState.Error, error);
                    return;
                }

                lock (_sync)
                {
                    _process = process;
                    _pid = process!.Id;
                    _stderrTail.Clear();
                }

                _log.Info($"winws started, PID {process!.Id} (restart: {isRestart}, strategy: {strategyId})");
            }
            finally
            {
                _gate.Release();
            }

            // Same 2 s liveness check the app used to do locally.
            await Task.Delay(TimeSpan.FromSeconds(2), ct).ConfigureAwait(false);

            if (ct.IsCancellationRequested || !IsGenerationCurrent(generation))
            {
                return;
            }

            bool exited;
            int exitCode = 0;
            try
            {
                exited = process.HasExited;
                if (exited)
                {
                    exitCode = process.ExitCode;
                }
            }
            catch (Exception)
            {
                exited = true;
            }

            if (exited)
            {
                var hint = LastStderrHint();
                var owned = false;
                lock (_sync)
                {
                    if (_generation == generation && ReferenceEquals(_process, process))
                    {
                        _process = null;
                        _pid = 0;
                        owned = true;
                    }
                }

                if (!owned)
                {
                    // A newer start/stop/watchdog transition already took ownership.
                    return;
                }

                process.Dispose();
                var suffix = string.IsNullOrWhiteSpace(hint) ? "" : $" Причина: {hint}";
                var message = $"winws завершился сразу после старта (exit code {exitCode}).{suffix}";
                _log.Error(message);
                SetStateIfCurrent(generation, BypassState.Error, message);
                return;
            }

            var becameRunning = false;
            lock (_sync)
            {
                if (_generation == generation && ReferenceEquals(_process, process))
                {
                    _state = BypassState.Running;
                    _pid = process.Id;
                    _message = $"PID {process.Id}";
                    becameRunning = true;
                }
            }

            if (becameRunning)
            {
                _log.Info($"winws running, PID {process.Id}");
            }
        }
        catch (OperationCanceledException)
        {
            _log.Info("winws start cancelled");
        }
        catch (Exception ex)
        {
            if (!ct.IsCancellationRequested && IsGenerationCurrent(generation))
            {
                _log.Error("Unexpected error while starting winws", ex);
                SetStateIfCurrent(generation, BypassState.Error, $"Ошибка запуска winws: {ex.Message}");
            }
        }
    }

    public List<string> BuildArguments(string? strategyArgs)
    {
        var template = string.IsNullOrWhiteSpace(strategyArgs) ? _settings.StrategyArgs : strategyArgs;
        if (string.IsNullOrWhiteSpace(template))
        {
            throw new InvalidOperationException("Аргументы стратегии пусты.");
        }

        var expanded = template
            .Replace("{bin}", _settings.BinDir.TrimEnd('\\'), StringComparison.OrdinalIgnoreCase)
            .Replace("{hostlist}", _settings.HostList, StringComparison.OrdinalIgnoreCase);

        // The app may only pick a strategy, never the executable or the working directory.
        // Validating here is the last line of defence: an unquoted --wf-raw in the template
        // would otherwise turn into a filter for all outbound traffic (BUG-02).
        string[] trustedRoots =
        [
            ServicePaths.Root,
            _settings.BinDir,
            Path.GetDirectoryName(_settings.HostList) ?? ""
        ];

        try
        {
            StrategyArgumentValidator.Validate(expanded, trustedRoots);
        }
        catch (InvalidOperationException ex)
        {
            _log.Error($"Strategy arguments rejected: {ex.Message}");
            throw;
        }

        var tokens = ArgumentTokenizer.Split(expanded);
        if (tokens.Count == 0)
        {
            throw new InvalidOperationException("Аргументы стратегии пусты.");
        }

        foreach (var token in tokens)
        {
            if (token.StartsWith("--hostlist=", StringComparison.OrdinalIgnoreCase))
            {
                var path = token["--hostlist=".Length..].Trim('"');
                if (!File.Exists(path))
                {
                    throw new FileNotFoundException($"Файл списка доменов не найден: {path}");
                }
            }
        }

        return tokens;
    }

    private async Task<(bool Ok, string Message)> RunDryRunAsync(
        IReadOnlyList<string> tokens,
        CancellationToken ct)
    {
        var psi = new ProcessStartInfo(_settings.WinwsPath)
        {
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            WorkingDirectory = _settings.BinDir
        };

        foreach (var token in tokens)
        {
            psi.ArgumentList.Add(token);
        }

        psi.ArgumentList.Add("--dry-run");

        using var process = new Process { StartInfo = psi };
        try
        {
            if (!process.Start())
            {
                return (false, "Не удалось запустить winws.exe для dry-run.");
            }
        }
        catch (Win32Exception ex) when (ex.NativeErrorCode is 1223 or 740)
        {
            return (false, "winws.exe требует прав администратора. Служба должна работать от SYSTEM.");
        }
        catch (Exception ex)
        {
            return (false, $"Ошибка запуска dry-run: {ex.Message}");
        }

        var stdoutTask = process.StandardOutput.ReadToEndAsync(CancellationToken.None);
        var stderrTask = process.StandardError.ReadToEndAsync(CancellationToken.None);

        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
        timeout.CancelAfter(TimeSpan.FromSeconds(15));

        try
        {
            await process.WaitForExitAsync(timeout.Token).ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
            try
            {
                process.Kill(entireProcessTree: true);
            }
            catch
            {
                // ignored
            }

            // Drain both pipes after the kill so the ReadToEndAsync tasks finish
            // and never fault unobserved.
            try
            {
                await Task.WhenAll(stdoutTask, stderrTask)
                    .WaitAsync(TimeSpan.FromSeconds(2))
                    .ConfigureAwait(false);
            }
            catch
            {
                // ignored
            }

            if (ct.IsCancellationRequested)
            {
                throw;
            }

            return (false, "dry-run не завершился за 15 секунд.");
        }

        var stdout = await stdoutTask.ConfigureAwait(false);
        var stderr = await stderrTask.ConfigureAwait(false);

        if (process.ExitCode != 0)
        {
            var text = string.Join(" ", new[] { stderr, stdout }.Where(s => !string.IsNullOrWhiteSpace(s)));
            return (false, $"dry-run завершился с кодом {process.ExitCode}: {Trim(text)}");
        }

        return (true, string.IsNullOrWhiteSpace(stderr + stdout) ? "exit code 0" : $"exit code 0, {Trim(stderr + stdout)}");
    }

    private bool TryStartProcess(
        IReadOnlyList<string> tokens,
        out Process? process,
        out string error)
    {
        process = null;
        error = "";

        var psi = new ProcessStartInfo(_settings.WinwsPath)
        {
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            WorkingDirectory = _settings.BinDir
        };

        foreach (var token in tokens)
        {
            psi.ArgumentList.Add(token);
        }

        var candidate = new Process { StartInfo = psi };

        candidate.OutputDataReceived += (_, e) =>
        {
            if (e.Data is not null)
            {
                _log.Winws("OUT", e.Data);
            }
        };

        candidate.ErrorDataReceived += (_, e) =>
        {
            if (e.Data is null)
            {
                return;
            }

            _log.Winws("ERR", e.Data);
            lock (_sync)
            {
                _stderrTail.Enqueue(e.Data);
                while (_stderrTail.Count > 8)
                {
                    _stderrTail.Dequeue();
                }
            }
        };

        try
        {
            if (!candidate.Start())
            {
                error = "Process.Start вернул false.";
                candidate.Dispose();
                return false;
            }
        }
        catch (Win32Exception ex) when (ex.NativeErrorCode is 1223 or 740)
        {
            error = "winws.exe требует прав администратора. Служба должна работать от SYSTEM.";
            candidate.Dispose();
            return false;
        }
        catch (Exception ex)
        {
            error = $"Не удалось запустить winws.exe: {ex.Message}";
            candidate.Dispose();
            return false;
        }

        candidate.BeginOutputReadLine();
        candidate.BeginErrorReadLine();
        process = candidate;
        return true;
    }

    private List<Process> FindForeignInstances()
    {
        var result = new List<Process>();
        var ownPid = 0;
        lock (_sync)
        {
            ownPid = _pid;
        }

        foreach (var name in ForeignProcessNames)
        {
            Process[] candidates;
            try
            {
                candidates = Process.GetProcessesByName(name);
            }
            catch
            {
                continue;
            }

            foreach (var candidate in candidates)
            {
                if (candidate.Id == ownPid)
                {
                    candidate.Dispose();
                    continue;
                }

                result.Add(candidate);
            }
        }

        return result;
    }

    private void StopProcess(Process process)
    {
        int pid = 0;
        try
        {
            pid = process.Id;
            if (!process.HasExited)
            {
                _log.Info($"Killing winws PID {pid}");
                process.Kill(entireProcessTree: true);
                if (!process.WaitForExit(3000))
                {
                    _log.Warn($"winws PID {pid} did not exit within 3 s");
                }
            }
        }
        catch (Exception ex)
        {
            _log.Warn($"Failed to stop winws PID {pid}: {ex.GetType().Name}: {ex.Message}");
        }
        finally
        {
            ClearProcess(process);
            process.Dispose();
        }
    }

    private Process? GetProcess()
    {
        lock (_sync)
        {
            return _process;
        }
    }

    private void ClearProcess(Process process)
    {
        lock (_sync)
        {
            if (ReferenceEquals(_process, process))
            {
                _process = null;
                _pid = 0;
            }
        }
    }

    private static bool IsAlive(Process? process)
    {
        if (process is null)
        {
            return false;
        }

        try
        {
            return !process.HasExited;
        }
        catch
        {
            return false;
        }
    }

    private string? LastStderrHint()
    {
        lock (_sync)
        {
            return _stderrTail.Count == 0 ? null : _stderrTail.Last();
        }
    }

    private void PruneRestarts()
    {
        var window = TimeSpan.FromMinutes(Math.Max(1, _settings.RestartWindowMinutes));
        var cutoff = DateTime.UtcNow - window;
        while (_restartTimes.Count > 0 && _restartTimes.Peek() < cutoff)
        {
            _restartTimes.Dequeue();
        }
    }

    private void SetState(BypassState state, string message)
    {
        var changed = false;
        lock (_sync)
        {
            changed = _state != state || _message != message;
            _state = state;
            _message = message;
        }

        if (changed)
        {
            _log.Info($"State -> {state.ToString().ToLowerInvariant()}: {message}");
        }
    }

    private static string Trim(string text)
    {
        text = text.Replace("\r", " ").Replace("\n", " ").Trim();
        return text.Length <= 500 ? text : text[..500] + "...";
    }

    public void Dispose()
    {
        if (_disposed)
        {
            return;
        }

        _disposed = true;
        _lifetime.Cancel();

        try
        {
            _startCts?.Cancel();
        }
        catch (ObjectDisposedException)
        {
            // ignored
        }

        NextGeneration();

        // Serialize with a start that may already be inside its gate section so
        // a process spawned just before shutdown is still stopped.
        var acquired = false;
        try
        {
            acquired = _gate.Wait(TimeSpan.FromSeconds(3));
            var process = GetProcess();
            if (process is not null)
            {
                StopProcess(process);
            }
        }
        catch (Exception ex)
        {
            _log.Warn($"Failed to stop winws during dispose: {ex.GetType().Name}: {ex.Message}");
        }
        finally
        {
            if (acquired)
            {
                _gate.Release();
            }
        }
    }
}
