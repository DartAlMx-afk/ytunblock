using System.ComponentModel;
using System.Diagnostics;
using System.Security.Cryptography;
using System.Security.Principal;
using System.Text;
using YtUnblock.App.Models;

namespace YtUnblock.App.Services;
public enum WinwsStatus
{
    Off,
    Starting,
    On,
    Error,
    Conflict,

    /// <summary>The service watchdog gave up after repeated crashes (BUG-09).</summary>
    Paused
}

/// <summary>
/// Owns at most one winws.exe process started by this application.
/// Foreign winws/goodbyedpi instances are never touched.
/// </summary>
public sealed class WinwsController : IDisposable
{
    private static readonly string[] ForeignProcessNames = ["winws", "goodbyedpi", "goodbyeDPI"];

    private readonly AppLogger _log;
    private readonly ServiceClient _service;
    private readonly object _gate = new();
    // Serialises Initialize/Start/Stop so concurrent UI, timer, monitor and
    // autotune calls cannot interleave service transitions or overwrite the
    // fingerprint of a different strategy. Refresh only takes it when free.
    private readonly SemaphoreSlim _opLock = new(1, 1);
    private readonly Queue<string> _stderrTail = new();
    private Process? _process;
    private int _processId;
    private bool _stopping;
    private bool _disposed;
    private bool _serviceAvailable;
    private bool _startedViaService;
    private string _activeFingerprint = "";

    public WinwsController(AppLogger log)
    {
        _log = log;
        _service = new ServiceClient(log);
    }

    public bool IsServiceAvailable => _serviceAvailable;

    /// <summary>Fingerprint of the argument line currently applied by this controller.</summary>
    public string ActiveFingerprint => _activeFingerprint;

    /// <summary>
    /// Strategy id + filter + final (filter-applied) argument line. Comparing only
    /// the strategy id kept a stale hostlist bypass alive when the user switched to
    /// the port filter (BUG-01).
    /// </summary>
    public static string Fingerprint(AppSettings settings)
    {
        var args = BypassArgumentBuilder.ApplyFilterToString(settings.StrategyArgs, settings.BypassFilter);
        var raw = $"{settings.StrategyId}|{settings.BypassFilter}|{args}";
        var hash = SHA256.HashData(Encoding.UTF8.GetBytes(raw));
        return Convert.ToHexString(hash)[..16];
    }

    public WinwsStatus Status { get; private set; } = WinwsStatus.Off;

    public string? StatusDetail { get; private set; }

    public int? ProcessId
    {
        get
        {
            lock (_gate)
            {
                return _processId == 0 ? null : _processId;
            }
        }
    }

    public event EventHandler? StateChanged;

    public static bool IsRunningElevated()
    {
        using var identity = WindowsIdentity.GetCurrent();
        var principal = new WindowsPrincipal(identity);
        return principal.IsInRole(WindowsBuiltInRole.Administrator);
    }

    /// <summary>Returns other winws / goodbyedpi processes that this app does not own.</summary>
    public IReadOnlyList<Process> FindForeignInstances()
    {
        var result = new List<Process>();
        var ownPid = ProcessId;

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

    /// <summary>
    /// Pings the service once at app startup. When it is installed, the app
    /// never launches winws itself; when it is not, the old local path stays
    /// available and is clearly marked in the UI detail.
    /// </summary>
    public async Task<bool> InitializeAsync(
        AppSettings settings,
        TimeSpan? readinessTimeout = null,
        CancellationToken ct = default)
    {
        await _opLock.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            return await InitializeCoreAsync(settings, readinessTimeout, ct).ConfigureAwait(false);
        }
        finally
        {
            _opLock.Release();
        }
    }

    private async Task<bool> InitializeCoreAsync(
        AppSettings settings,
        TimeSpan? readinessTimeout,
        CancellationToken ct)
    {
        if (_disposed)
        {
            return false;
        }

        var ping = await _service.PingAsync(ct).ConfigureAwait(false);
        if (!ping.Available)
        {
            _serviceAvailable = false;
            _log.Warn($"Bypass service is unavailable: {ping.Message} Local fallback will need administrator rights.");
            SetStatus(WinwsStatus.Off, null);
            return false;
        }

        _serviceAvailable = true;
        var status = await _service.GetStatusAsync(ct).ConfigureAwait(false);

        // Service starts winws at boot; give it a short window to finish before
        // painting the status, instead of showing a stuck "starting" forever.
        var budget = readinessTimeout ?? TimeSpan.FromSeconds(10);
        if (status.Available && status.IsStarting)
        {
            var deadline = DateTime.UtcNow + budget;
            while (DateTime.UtcNow < deadline && status.IsStarting && !ct.IsCancellationRequested)
            {
                await Task.Delay(300, ct).ConfigureAwait(false);
                status = await _service.GetStatusAsync(ct).ConfigureAwait(false);
                if (!status.Available)
                {
                    break;
                }
            }
        }

        if (status.Available)
        {
            var wasRunning = status.IsRunning;
            if (wasRunning)
            {
                // The service boots winws from its own service-settings.json, which
                // normally uses the hostlist template. A port-filter profile cannot be
                // verified over IPC, so it is always re-applied once per app launch.
                var desired = Fingerprint(settings);
                var desiredArgs = BypassArgumentBuilder.ApplyFilterToString(settings.StrategyArgs, settings.BypassFilter);
                var idMatches = string.Equals(status.StrategyId, settings.StrategyId, StringComparison.OrdinalIgnoreCase);
                var argsMatch = ArgsMatch(status, desiredArgs);
                var filterNeedsRestart = BypassArgumentBuilder.IsPortsMode(settings.BypassFilter);
                var fingerprintMatches =
                    string.Equals(settings.ActiveBypassFingerprint, desired, StringComparison.OrdinalIgnoreCase);

                if (!idMatches || !argsMatch || !fingerprintMatches || filterNeedsRestart)
                {
                    _log.Info(
                        $"Service runs strategy {status.StrategyId}; app wants {settings.StrategyId}/{settings.BypassFilter}; " +
                        $"args {(argsMatch ? "match" : "differ")}, " +
                        $"fingerprint {(fingerprintMatches ? "matches" : "differs")} -> restarting the bypass");
                    var stopped = await _service.StopAsync(ct).ConfigureAwait(false);
                    status = stopped.Available
                        ? await _service.StartAsync(settings.StrategyId, desiredArgs, ct).ConfigureAwait(false)
                        : stopped;
                }

                ApplyServiceResult(status, trackStarted: false);
                if (status.IsRunning)
                {
                    if (StrategyMatches(status, settings.StrategyId, desiredArgs))
                    {
                        _activeFingerprint = desired;
                    }
                    else
                    {
                        _activeFingerprint = "";
                        _log.Warn(
                            $"Service ignored the requested strategy: asked {settings.StrategyId}, " +
                            $"running {status.StrategyId}; args {(ArgsMatch(status, desiredArgs) ? "match" : "differ")}");
                        SetStatus(WinwsStatus.Error, MismatchDetail(status, settings.StrategyId));
                    }
                }
            }
            else
            {
                ApplyServiceResult(status, trackStarted: false);
            }

            _log.Info(
                $"Bypass service is available: state={status.State}, pid={status.Pid}, strategy={status.StrategyId}");
        }
        else
        {
            _log.Warn($"Bypass service answered ping but status failed: {status.Message}");
            SetStatus(WinwsStatus.Off, status.Message);
        }

        _log.Info($"Settings (service mode): strategy {settings.StrategyId}, filter {settings.BypassFilter}");
        return true;
    }

    /// <summary>
    /// Cheap status poll (used every few seconds by the shell). Keeps the UI honest
    /// when the service watchdog restarts winws or pauses after repeated crashes
    /// (BUG-09); no-op when state and message did not change. Skipped while a
    /// Start/Stop/Initialize operation is in flight so it cannot paint stale state.
    /// </summary>
    public async Task RefreshStatusAsync(CancellationToken ct = default)
    {
        if (!_serviceAvailable || !await _opLock.WaitAsync(0).ConfigureAwait(false))
        {
            return;
        }

        try
        {
            if (!_serviceAvailable)
            {
                return;
            }

            var status = await _service.GetStatusAsync(ct).ConfigureAwait(false);
            if (!status.Available)
            {
                _serviceAvailable = false;
                SetStatus(WinwsStatus.Off, status.Message);
                return;
            }

            ApplyServiceResult(status, trackStarted: false);
        }
        catch (OperationCanceledException)
        {
            // shutdown
        }
        catch (Exception ex)
        {
            _log.Warn($"Status refresh failed: {ex.GetType().Name}: {ex.Message}");
        }
        finally
        {
            _opLock.Release();
        }
    }

    public async Task StartAsync(AppSettings settings, CancellationToken ct = default)
    {
        await _opLock.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            await StartCoreAsync(settings, ct).ConfigureAwait(false);
        }
        finally
        {
            _opLock.Release();
        }
    }

    /// <summary>
    /// Compares the argument line reported by the service with the one the app
    /// sent. An empty reported value means an older service without the field:
    /// nothing to compare, keep the id-only check.
    /// </summary>
    private static bool ArgsMatch(ServiceResult result, string? expectedArgs) =>
        expectedArgs is null
        || string.IsNullOrWhiteSpace(result.StrategyArgs)
        || string.Equals(result.StrategyArgs.Trim(), expectedArgs.Trim(), StringComparison.OrdinalIgnoreCase);

    private static bool StrategyMatches(ServiceResult result, string strategyId, string? expectedArgs = null) =>
        (string.IsNullOrWhiteSpace(result.StrategyId)
         || string.Equals(result.StrategyId, strategyId, StringComparison.OrdinalIgnoreCase))
        && ArgsMatch(result, expectedArgs);

    private static string MismatchDetail(ServiceResult result, string strategyId)
    {
        var idDiffers = !string.IsNullOrWhiteSpace(result.StrategyId)
                        && !string.Equals(result.StrategyId, strategyId, StringComparison.OrdinalIgnoreCase);
        return idDiffers
            ? $"Служба запущена с другой стратегией: {result.StrategyId}"
            : "Служба запущена с другими аргументами стратегии";
    }

    private async Task StartCoreAsync(AppSettings settings, CancellationToken ct)
    {
        if (_disposed)
        {
            return;
        }

        var desired = Fingerprint(settings);
        var desiredArgs = BypassArgumentBuilder.ApplyFilterToString(settings.StrategyArgs, settings.BypassFilter);

        if (Status is WinwsStatus.On or WinwsStatus.Starting)
        {
            if (Status == WinwsStatus.On
                && string.Equals(_activeFingerprint, desired, StringComparison.OrdinalIgnoreCase))
            {
                return;
            }

            _log.Info($"Bypass arguments changed ({_activeFingerprint} -> {desired}); restarting");
            await StopCoreAsync().ConfigureAwait(false);
        }

        _activeFingerprint = "";
        if (_serviceAvailable)
        {
            ServiceResult? existing = null;
            try
            {
                existing = await _service.GetStatusAsync(ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                throw;
            }
            catch (Exception ex)
            {
                _log.Warn($"Service status before start failed: {ex.GetType().Name}: {ex.Message}");
            }

            // The service may already be running a strategy it will not replace
            // on a new start request; stop it first when it runs something else
            // (different strategy id or different argument line).
            if (existing is { Available: true, IsRunning: true }
                && !StrategyMatches(existing, settings.StrategyId, desiredArgs))
            {
                _log.Info(
                    $"Service already runs {existing.StrategyId} " +
                    $"(args {(ArgsMatch(existing, desiredArgs) ? "match" : "differ")}); " +
                    $"stopping before starting {settings.StrategyId}");
                var preStop = await _service.StopAsync(ct).ConfigureAwait(false);
                if (!preStop.Available)
                {
                    _serviceAvailable = false;
                    _log.Warn($"Service became unavailable during pre-start stop: {preStop.Message}");
                }
            }

            if (_serviceAvailable)
            {
                ServiceResult result;
                try
                {
                    result = await _service.StartAsync(settings.StrategyId, desiredArgs, ct).ConfigureAwait(false);
                }
                catch (OperationCanceledException) when (ct.IsCancellationRequested)
                {
                    throw;
                }

                // If the reply reports another strategy or another argument line
                // than requested, force stop + start once and verify the result.
                if (result.Available && result.IsRunning && !StrategyMatches(result, settings.StrategyId, desiredArgs))
                {
                    _log.Warn(
                        $"Service kept running {result.StrategyId} with " +
                        $"{(ArgsMatch(result, desiredArgs) ? "matching" : "different")} args instead of {settings.StrategyId}; " +
                        "forcing stop+start");
                    var forcedStop = await _service.StopAsync(ct).ConfigureAwait(false);
                    if (forcedStop.Available)
                    {
                        result = await _service.StartAsync(settings.StrategyId, desiredArgs, ct).ConfigureAwait(false);
                    }
                    else
                    {
                        result = forcedStop;
                        _serviceAvailable = false;
                    }
                }

                if (result.Available)
                {
                    _log.Info($"Service start: state={result.State}, pid={result.Pid}, {result.Message}");
                    ApplyServiceResult(result, trackStarted: true);
                    if (result.IsRunning || result.IsStarting)
                    {
                        if (StrategyMatches(result, settings.StrategyId, desiredArgs))
                        {
                            _activeFingerprint = desired;
                        }
                        else
                        {
                            _activeFingerprint = "";
                            _log.Warn(
                                $"Service ignored the requested strategy: asked {settings.StrategyId}, " +
                                $"running {result.StrategyId}; args {(ArgsMatch(result, desiredArgs) ? "match" : "differ")}");
                            SetStatus(WinwsStatus.Error, MismatchDetail(result, settings.StrategyId));
                        }
                    }
                    else
                    {
                        _activeFingerprint = "";
                    }

                    return;
                }

                _serviceAvailable = false;
                _log.Warn($"Service became unavailable during start: {result.Message} Falling back to local winws.");
            }
        }

        await StartLocalAsync(settings, serviceUnavailable: true, ct).ConfigureAwait(false);
        if (Status == WinwsStatus.On)
        {
            _activeFingerprint = desired;
        }
    }

    private async Task StartLocalAsync(
        AppSettings settings,
        bool serviceUnavailable,
        CancellationToken ct)
    {
        var note = serviceUnavailable ? "Служба недоступна. " : "";
        void SetLocal(WinwsStatus status, string? detail)
        {
            SetStatus(
                status,
                string.IsNullOrWhiteSpace(detail)
                    ? (serviceUnavailable ? "Служба недоступна" : null)
                    : note + detail);
        }

        if (Status is WinwsStatus.On or WinwsStatus.Starting)
        {
            return;
        }

        var foreign = FindForeignInstances();
        if (foreign.Count > 0)
        {
            var names = string.Join(", ", foreign.Select(p => $"{p.ProcessName} PID {p.Id}"));
            foreach (var p in foreign)
            {
                p.Dispose();
            }

            var detail = $"Обнаружен чужой процесс: {names}. Остановите его вручную - приложение не трогает чужие процессы.";
            _log.Warn(detail);
            SetLocal(WinwsStatus.Conflict, detail);
            return;
        }

        var exe = settings.WinwsPath;
        var binDir = settings.BinDir;

        if (string.IsNullOrWhiteSpace(exe) || !File.Exists(exe))
        {
            // settings.json from another PC may still point at a missing bundle;
            // fall back to the ProgramData bundle installed by the MSI. A valid
            // user-selected bundle is never overridden.
            var fallbackRoot = AppSettings.DefaultBundleRoot;
            var fallbackExe = Path.Combine(fallbackRoot, "bin", "winws.exe");
            var fallbackBin = Path.Combine(fallbackRoot, "bin");
            if (File.Exists(fallbackExe) && Directory.Exists(fallbackBin))
            {
                _log.Warn($"winws.exe not found at '{exe}', using ProgramData bundle '{fallbackRoot}'");
                settings = settings.Clone();
                settings.WinwsPath = fallbackExe;
                settings.BinDir = fallbackBin;
                if (string.IsNullOrWhiteSpace(settings.HostList) || !File.Exists(settings.HostList))
                {
                    var fallbackHostList = Path.Combine(fallbackRoot, "lists", "list-google.txt");
                    if (File.Exists(fallbackHostList))
                    {
                        settings.HostList = fallbackHostList;
                    }
                }

                exe = settings.WinwsPath;
                binDir = settings.BinDir;
            }
        }

        if (string.IsNullOrWhiteSpace(exe) || !File.Exists(exe))
        {
            SetLocal(WinwsStatus.Error, $"winws.exe не найден: {exe}");
            _log.Error($"winws.exe not found at '{exe}'");
            return;
        }

        if (string.IsNullOrWhiteSpace(binDir) || !Directory.Exists(binDir))
        {
            SetLocal(WinwsStatus.Error, $"Папка bin не найдена: {binDir}");
            _log.Error($"bin directory not found at '{binDir}'");
            return;
        }

        List<string> args;
        try
        {
            args = BuildArguments(settings);
        }
        catch (Exception ex)
        {
            SetLocal(WinwsStatus.Error, ex.Message);
            _log.Error("Failed to build winws arguments", ex);
            return;
        }

        SetLocal(WinwsStatus.Starting, "Проверка аргументов (--dry-run)...");
        _log.Info($"winws dry-run: \"{exe}\" {string.Join(' ', args)} --dry-run");

        var dryRun = await RunDryRunAsync(exe, args, binDir, ct).ConfigureAwait(false);
        if (!dryRun.Ok)
        {
            SetLocal(WinwsStatus.Error, dryRun.Message);
            _log.Error($"winws dry-run failed: {dryRun.Message}");
            return;
        }

        _log.Info($"winws dry-run OK: {dryRun.Message}");

        SetLocal(WinwsStatus.Starting, "Запуск winws...");
        if (!TryStartProcess(exe, args, binDir, out var started, out var startError))
        {
            SetLocal(WinwsStatus.Error, startError);
            _log.Error($"winws start failed: {startError}");
            return;
        }

        lock (_gate)
        {
            _process = started;
            _processId = started!.Id;
            _stopping = false;
        }

        _log.Info($"winws started, PID {started!.Id}");

        // Give WinDivert a moment to bind; a process that dies here is a hard failure.
        try
        {
            await Task.Delay(2000, ct).ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
            // A cancelled start must not leave an untracked winws behind.
            await StopLocalAsync().ConfigureAwait(false);
            throw;
        }

        bool exited;
        int exitCode = 0;
        try
        {
            exited = started.HasExited;
            if (exited)
            {
                exitCode = started.ExitCode;
            }
        }
        catch (InvalidOperationException)
        {
            exited = true;
        }

        if (exited)
        {
            var hint = TakeStderrHint();
            var suffix = hint is null ? "" : $" Причина: {hint}";
            SetLocal(
                WinwsStatus.Error,
                $"winws завершился сразу после старта (exit code {exitCode}).{suffix} См. winws-лог.");
            _log.Error($"winws exited within 2 s, exit code {exitCode}. {hint}");
            return;
        }

        SetStatus(
            WinwsStatus.On,
            serviceUnavailable
                ? $"PID {started.Id}. Служба недоступна - локальный запуск."
                : $"PID {started.Id}");
    }

    public async Task StopAsync()
    {
        await _opLock.WaitAsync().ConfigureAwait(false);
        try
        {
            await StopCoreAsync().ConfigureAwait(false);
        }
        finally
        {
            _opLock.Release();
        }
    }

    private async Task StopCoreAsync()
    {
        if (_serviceAvailable)
        {
            ServiceResult result;
            try
            {
                result = await _service.StopAsync().ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                _log.Warn($"Service stop failed: {ex.GetType().Name}: {ex.Message}");
                _serviceAvailable = false;
                result = ServiceResult.Unavailable(ex.Message);
            }

            if (result.Available)
            {
                _log.Info($"Service stop: state={result.State}, {result.Message}");
                ApplyServiceResult(result, trackStarted: false);
                _startedViaService = false;
                _activeFingerprint = "";
                return;
            }

            _serviceAvailable = false;
            _log.Warn($"Service became unavailable during stop: {result.Message}. Falling back to local control.");
        }

        await StopLocalAsync().ConfigureAwait(false);
    }

    private async Task StopLocalAsync()
    {
        Process? process;
        int pid;
        lock (_gate)
        {
            process = _process;
            pid = _processId;
            _stopping = true;
        }

        if (process is null)
        {
            lock (_gate)
            {
                _process = null;
                _processId = 0;
                _stopping = false;
            }

            _startedViaService = false;
            SetStatus(WinwsStatus.Off, null);
            _activeFingerprint = "";
            return;
        }

        try
        {
            if (!process.HasExited)
            {
                _log.Info($"Stopping own winws PID {pid}");
                process.Kill(entireProcessTree: true);
                using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(5));
                try
                {
                    await process.WaitForExitAsync(timeout.Token).ConfigureAwait(false);
                }
                catch (OperationCanceledException)
                {
                    _log.Warn($"winws PID {pid} did not exit within 5 s");
                }
            }
        }
        catch (Exception ex)
        {
            _log.Warn($"Failed to stop winws PID {pid}: {ex.GetType().Name}: {ex.Message}");
        }
        finally
        {
            lock (_gate)
            {
                _process = null;
                _processId = 0;
                _stopping = false;
            }

            _startedViaService = false;
            process.Dispose();
            SetStatus(WinwsStatus.Off, null);
            _activeFingerprint = "";
        }
    }

    public List<string> BuildArguments(AppSettings settings)
    {
        var template = string.IsNullOrWhiteSpace(settings.StrategyArgs)
            ? AppSettings.CreateDefault().StrategyArgs
            : settings.StrategyArgs;

        var args = template
            .Replace("{bin}", settings.BinDir.TrimEnd('\\'), StringComparison.OrdinalIgnoreCase)
            .Replace("{hostlist}", settings.HostList, StringComparison.OrdinalIgnoreCase);

        var tokens = ArgumentTokenizer.Split(args);
        if (tokens.Count == 0)
        {
            throw new InvalidOperationException("Аргументы стратегии пусты.");
        }

        tokens = BypassArgumentBuilder.ApplyFilter(tokens, settings.BypassFilter);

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
        string exe,
        IReadOnlyList<string> args,
        string workingDirectory,
        CancellationToken ct)
    {
        var psi = new ProcessStartInfo(exe)
        {
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            WorkingDirectory = workingDirectory
        };

        foreach (var arg in args)
        {
            psi.ArgumentList.Add(arg);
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
            return (false, "winws.exe требует прав администратора. Перезапустите YtUnblock от имени администратора.");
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
        string exe,
        IReadOnlyList<string> args,
        string workingDirectory,
        out Process? process,
        out string error)
    {
        process = null;
        error = "";

        var psi = new ProcessStartInfo(exe)
        {
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            WorkingDirectory = workingDirectory
        };

        foreach (var arg in args)
        {
            psi.ArgumentList.Add(arg);
        }

        var candidate = new Process
        {
            StartInfo = psi,
            EnableRaisingEvents = true
        };

        candidate.OutputDataReceived += (_, e) =>
        {
            if (e.Data is not null)
            {
                _log.WriteWinws("OUT", e.Data);
            }
        };

        candidate.ErrorDataReceived += (_, e) =>
        {
            if (e.Data is null)
            {
                return;
            }

            _log.WriteWinws("ERR", e.Data);
            lock (_stderrTail)
            {
                _stderrTail.Enqueue(e.Data);
                while (_stderrTail.Count > 8)
                {
                    _stderrTail.Dequeue();
                }
            }
        };

        candidate.Exited += OnOwnedProcessExited;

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
            error = "winws.exe требует прав администратора. Перезапустите YtUnblock от имени администратора.";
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

    private void OnOwnedProcessExited(object? sender, EventArgs e)
    {
        int pid;
        lock (_gate)
        {
            // Ignore exits of a process we already stopped or replaced.
            if (_stopping || !ReferenceEquals(_process, sender))
            {
                return;
            }

            pid = _processId;
            _process = null;
            _processId = 0;
            _activeFingerprint = "";
        }

        var hint = TakeStderrHint();
        _log.Warn($"winws PID {pid} exited unexpectedly. {hint}");

        SetStatus(
            WinwsStatus.Error,
            hint is null
                ? "winws неожиданно завершился. См. winws-лог."
                : $"winws неожиданно завершился: {hint}");
    }

    private string? TakeStderrHint()
    {
        lock (_stderrTail)
        {
            return _stderrTail.Count == 0 ? null : _stderrTail.Last();
        }
    }

    private void ApplyServiceResult(ServiceResult result, bool trackStarted)
    {
        lock (_gate)
        {
            _processId = result.Pid ?? 0;
        }

        switch (result.State.Trim().ToLowerInvariant())
        {
            case "running":
                if (trackStarted)
                {
                    _startedViaService = true;
                }

                SetStatus(
                    WinwsStatus.On,
                    string.IsNullOrWhiteSpace(result.Message)
                        ? (result.Pid is int pid ? $"PID {pid}" : null)
                        : result.Message);
                break;

            case "starting":
                if (trackStarted)
                {
                    _startedViaService = true;
                }

                SetStatus(WinwsStatus.Starting, result.Message);
                break;

            case "stopped":
                _startedViaService = false;
                lock (_gate)
                {
                    _processId = 0;
                }

                _activeFingerprint = "";
                SetStatus(WinwsStatus.Off, null);
                break;

            case "conflict":
                SetStatus(WinwsStatus.Conflict, result.Message);
                break;

            case "error":
                if (IsWatchdogPaused(result.Message))
                {
                    SetStatus(WinwsStatus.Paused, result.Message);
                    break;
                }

                SetStatus(WinwsStatus.Error, result.Message);
                break;

            default:
                _log.Warn($"Unknown service state '{result.State}'");
                SetStatus(WinwsStatus.Error, result.Message);
                break;
        }
    }

    private static bool IsWatchdogPaused(string? message) =>
        !string.IsNullOrWhiteSpace(message)
        && message.Contains("приостановлен", StringComparison.OrdinalIgnoreCase);

    private void SetStatus(WinwsStatus status, string? detail)
    {
        if (Status == status && string.Equals(StatusDetail, detail, StringComparison.Ordinal))
        {
            return;
        }

        Status = status;
        StatusDetail = detail;
        _log.Info($"Bypass state: {status}{(string.IsNullOrWhiteSpace(detail) ? "" : " | " + detail)}");
        StateChanged?.Invoke(this, EventArgs.Empty);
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

        // The service owns winws. Stop it on app exit only when this session
        // started it; a bypass that was already running before the app opened
        // is intentionally left alone.
        if (_serviceAvailable && _startedViaService)
        {
            try
            {
                using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(3));
                var result = _service.StopAsync(timeout.Token).GetAwaiter().GetResult();
                _log.Info($"Service stop on shutdown: {result.State} {result.Message}");
            }
            catch (Exception ex)
            {
                _log.Warn($"Could not stop the service-owned winws on shutdown: {ex.GetType().Name}: {ex.Message}");
            }

            _startedViaService = false;
        }

        Process? process;
        int pid;
        lock (_gate)
        {
            process = _process;
            pid = _processId;
            _stopping = true;
        }

        if (process is null)
        {
            return;
        }

        try
        {
            if (!process.HasExited)
            {
                _log.Info($"Killing own winws PID {pid} on shutdown");
                process.Kill(entireProcessTree: true);
                process.WaitForExit(3000);
            }
        }
        catch
        {
            // ignored
        }
        finally
        {
            process.Dispose();
        }
    }
}
