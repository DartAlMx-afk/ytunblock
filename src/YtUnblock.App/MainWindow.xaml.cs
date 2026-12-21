using System.Collections.ObjectModel;
using System.ComponentModel;
using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Security.Principal;
using System.Text.Json;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Media.Imaging;
using Microsoft.Web.WebView2.Core;
using YtUnblock.App.Models;
using YtUnblock.App.Services;
using Brush = System.Windows.Media.Brush;
using Point = System.Windows.Point;
using WinForms = System.Windows.Forms;

namespace YtUnblock.App;

public partial class MainWindow : Window
{
    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        PropertyNameCaseInsensitive = true,
        ReadCommentHandling = JsonCommentHandling.Skip,
        AllowTrailingCommas = true
    };

    private enum OverlayMode
    {
        None,
        Connection,
        Elevation,
        Browser
    }

    private sealed record ToastMessage(string Text, DateTime At);

    private sealed record DeferredEvent(string Kind, DeferredVideo Video, DateTime At, bool FilesDeleted, bool FilesKept = false);

    private readonly AppLogger _log = AppLogger.Instance;
    private readonly SettingsStore _settingsStore;
    private readonly DeferredStore _deferred;
    private readonly DownloadService _downloads;
    private readonly UpdateService _updates;
    private readonly LocalMediaServer _media;
    private readonly WinwsController _winws;
    private readonly IpPinService _ipPin;
    private readonly AutotuneService _autotune;
    private readonly AutotuneProfileStore _profiles;
    private NetworkIdentity _network = NetworkFingerprint.Get();
    private readonly ObservableCollection<ProbeStepVm> _probeSteps = [];
    private readonly string? _screenshotPath = App.ScreenshotPath;
    private readonly string? _screenshotView = App.ScreenshotView;
    private readonly bool _elevated = WinwsController.IsRunningElevated();

    private AppSettings _settings;
    private List<Strategy> _strategies = [];
    private IpPinResult? _pins;
    private string? _ffmpegPath;
    private bool _pinsTlsVerified = true;
    private bool _pinsRecheckPending;
    private LocalProxyServer? _proxy;
    private string _browserDetail = "";
    private string _technicalDetail = "";
    private bool _suppressStrategyChange;
    private bool _browserInitialized;
    private bool _navigationCompleted;
    private bool _browserFailed;
    private bool _pendingOpenSettings;
    private bool _needsElevation;
    private bool _probing;
    private bool _probeSucceeded;
    private bool _speedBusy;
    private bool _browserImportBusy;
    private bool _signInPromptShownThisRun;
    private bool _signInPromptDismissedThisRun;
    private bool _signInPromptChecking;
    private bool _serviceUnavailable;
    private bool _startupFinished;
    private bool _exitRequested;
    private bool _videoFullScreen;
    private bool _appFullScreen;
    private bool _fullScreenLayoutApplied;
    private WindowState _savedWindowState;
    private WindowStyle _savedWindowStyle;
    private ResizeMode _savedResizeMode;
    private string _savedTitle = "";
    private GridLength _savedTopBarHeight;
    private Visibility _savedTopBarVisibility;
    private Rect _savedBounds;
    private bool _hasSavedBounds;
    private int _navAttempt;
    private DateTime _lastFullScreenToggleAt = DateTime.MinValue;
    private double? _speedMbps;
    private ToastMessage? _toast;
    private DeferredEvent? _deferredEvent;
    private OverlayMode _overlayMode;
    private CancellationTokenSource? _probeCts;
    private CancellationTokenSource? _navRetryCts;
    private readonly CancellationTokenSource _updateCts = new();
    private WinForms.NotifyIcon? _tray;
    private WinForms.ToolStripMenuItem? _trayToggle;
    private BypassMonitor? _monitor;
    private MonitorSnapshot _monitorSnapshot =
        new(MonitorState.Off, "Мониторинг выключен", "Обход не запущен", 0, "");
    private readonly HashSet<string> _monitorTried = new(StringComparer.OrdinalIgnoreCase);
    private List<Strategy> _rankedCandidates = [];
    private int? _proxyPort;
    private readonly System.Windows.Threading.DispatcherTimer _statusTimer = new()
    {
        Interval = TimeSpan.FromSeconds(5)
    };
    private readonly System.Windows.Threading.DispatcherTimer _pushTimer = new()
    {
        Interval = TimeSpan.FromMilliseconds(220)
    };
    private bool _pushDirty;
    private bool _pushLoopRunning;
    private CoreWebView2? _hookedCore;
    private bool _scriptRegistered;
    private bool _acceleratorAttached;
    private bool _cleanupDone;
    private readonly SemaphoreSlim _pinsLock = new(1, 1);
    private DoubleAnimation? _pulse;

    /// <summary>Set when Windows launched the app from the Startup folder and the tray is on.</summary>
    public bool StartHiddenRequested { get; private set; }

    public MainWindow()
    {
        InitializeComponent();

        if (App.WindowWidth is int width)
        {
            Width = width;
        }

        if (App.WindowHeight is int height)
        {
            Height = height;
        }

        _settingsStore = new SettingsStore(_log);
        _settings = _settingsStore.Load();
        _deferred = new DeferredStore(_log);
        StartHiddenRequested = App.IsAutostartLaunch && _settings.MinimizeToTray;
        _winws = new WinwsController(_log);
        _ipPin = new IpPinService(_log);
        _profiles = new AutotuneProfileStore(_log);
        _autotune = new AutotuneService(_log, _winws, _profiles, () => _proxy?.ResetEndpointHealth());
        _updates = new UpdateService(_log);

        // The single loopback proxy must exist before yt-dlp is ever invoked and
        // before WebView2 starts. It is also the measurement path in pin mode.
        EnsureMeasurementProxy();

        _downloads = new DownloadService(_log, new DownloadStore(_log));
        _downloads.ResetProxyCooldowns = () => _proxy?.ResetEndpointCooldowns();
        _media = new LocalMediaServer(_log, _downloads.Find, _downloads.Folder);
        _downloads.Changed += OnDownloadsChanged;
        _downloads.Finished += OnDownloadFinished;
        try
        {
            _media.Start();
        }
        catch (Exception ex)
        {
            _log.Error("Local media server could not start", ex);
        }

        ProbeSteps.ItemsSource = _probeSteps;

        // BeginInvoke (not Invoke): StateChanged can fire while WinwsController
        // holds its operation lock, and a synchronous UI dispatch from that
        // thread can deadlock with shutdown on the UI thread.
        _winws.StateChanged += (_, _) => Dispatcher.BeginInvoke(new Action(() =>
        {
            if (_exitRequested)
            {
                return;
            }

            UpdateStatusUi();
            RequestStatePush();
        }));

        if (System.Windows.Application.Current is { } app)
        {
            app.SessionEnding += (_, _) => _exitRequested = true;
        }

        _statusTimer.Tick += OnStatusTick;
        _pushTimer.Tick += OnPushTimerTick;
        Loaded += OnLoadedAsync;
        Closing += OnClosing;
        StateChanged += OnWindowStateChanged;
        PreviewKeyDown += OnWindowPreviewKeyDown;
    }

    private async void OnLoadedAsync(object sender, RoutedEventArgs e)
    {
        Loaded -= OnLoadedAsync;
        await BeginStartupAsync(hidden: false);
    }

    /// <summary>
    /// Entry point for a Startup-folder launch with the tray enabled: the window
    /// stays hidden so Windows sign-in is not interrupted by a foreground app.
    /// </summary>
    public async Task StartHiddenAsync()
    {
        await BeginStartupAsync(hidden: true);
    }

    private async Task BeginStartupAsync(bool hidden)
    {
        if (_startupFinished)
        {
            return;
        }

        _log.Info("=== YtUnblock started ===");
        _log.Info(hidden ? "Startup mode: hidden (tray)" : "Startup mode: window");
        _log.Info($"Settings: {_settingsStore.SettingsPath}");
        _log.Info($"Deferred list: {_deferred.FilePath} ({_deferred.Count} item(s))");
        _log.Info($"Downloads: {_downloads.Folder} ({_downloads.Snapshot().Count} item(s))");
        _log.Info($"yt-dlp: {ToolLocator.FindYtDlp() ?? "not found"}");
        _ffmpegPath = ToolLocator.FindFfmpeg();
        _log.Info($"ffmpeg: {_ffmpegPath ?? "not found"}");
        _log.Info($"winws: {_settings.WinwsPath}");
        _log.Info($"hostlist: {_settings.HostList}");
        _log.Info($"Elevated: {_elevated}");
        _log.Info($"Browser network mode: {_settings.ProxyMode}, winws filter: {_settings.BypassFilter}");
        _log.Info(
            $"Network: {_network.Label} · {_network.Fingerprint} · " +
            $"gateway {_network.Gateway} · mac {_network.Mac}");

        ApplyStartupSetting();
        ApplyTraySetting();

        LoadStrategies();
        ApplySavedAutotuneProfile();
        BindStrategies();
        RefreshRankedCandidates();

        StartText.Text = "Проверяю службу";
        StartDetail.Text = "Ждём готовности обхода.";

        var serviceAvailable = await _winws.InitializeAsync(_settings, TimeSpan.FromSeconds(10));
        _serviceUnavailable = !serviceAvailable;

        if (serviceAvailable)
        {
            _browserDetail = _winws.Status == WinwsStatus.On
                ? "Обход включён через службу"
                : "Служба обхода готова";
            _log.Info("Bypass is controlled by YtUnblockSvc; administrator rights are not needed");
        }
        else if (_elevated)
        {
            _browserDetail = "Служба недоступна — локальный режим.";
        }
        else
        {
            _browserDetail = "Обход недоступен";
        }

        UpdateStatusUi();

        // Block 3: turn the bypass on before the page loads, so the first frame
        // already has a working path. The setting is opt-out, not opt-in.
        if ((_settings.AutoStartBypass || _winws.Status is WinwsStatus.Paused) && (serviceAvailable || _elevated))
        {
            StartText.Text = "Запускаю обход";
            StartDetail.Text = "Это займёт несколько секунд.";
            await StartBypassAsync(reloadPage: false, quiet: true);
        }
        else if (!serviceAvailable && !_elevated)
        {
            _log.Info("Bypass auto-start skipped: the service is not installed and the app is not elevated");
            StartDetail.Text = "Обход недоступен. Установите службу — кнопка вверху.";
        }

        if (hidden)
        {
            _startupFinished = true;
            StartOverlay.Visibility = Visibility.Collapsed;
            _statusTimer.Start();
            _ = EnsureMeasurementProxy();
            StartMonitor();
            _log.Info("Hidden startup finished; browser will be created when the window is restored");
            return;
        }

        // Pin mode embeds host-resolver-rules into Chromium, so pins must exist
        // before WebView2 starts. Proxy mode resolves names in the loopback proxy:
        // resolve pins lazily in the background so DoH/TLS probes do not delay
        // the first page load (they are only needed for display and the speed test).
        var pinMode = IsPinMode();
        if (pinMode)
        {
            await ResolvePinsAsync();
        }

        await InitializeBrowserAsync();
        _startupFinished = true;
        _statusTimer.Start();
        if (!pinMode)
        {
            _ = ResolvePinsAsync();
        }

        StartMonitor();

        if (App.RunAutotuneOnStart)
        {
            _log.Info("QA: --autotune requested; starting autotune after the page opens");
            await Task.Delay(5000);

            if (App.CancelAutotune)
            {
                _log.Info("QA: autotune will be cancelled after 7 s");
                _ = Task.Run(async () =>
                {
                    await Task.Delay(7000);
                    try
                    {
                        _probeCts?.Cancel();
                    }
                    catch (ObjectDisposedException)
                    {
                        // the run already finished
                    }
                });
            }

            await BeginProbeAsync();
        }
    }

    /// <summary>
    /// Reuses the measured profile for this network. A missing profile, a changed
    /// catalog or an unknown strategy means "keep the current settings".
    /// </summary>
    private void ApplySavedAutotuneProfile()
    {
        var profile = _profiles.Load(_network.Fingerprint);
        if (profile is null)
        {
            _log.Info("No autotune profile for this network; current strategy will be used");
            return;
        }

        if (!string.Equals(profile.CatalogVersion, AutotuneService.CatalogVersion(), StringComparison.OrdinalIgnoreCase))
        {
            _log.Info("Autotune profile ignored: strategies.json changed since the measurement");
            return;
        }

        var strategy = _strategies.FirstOrDefault(
            s => string.Equals(s.Id, profile.StrategyId, StringComparison.OrdinalIgnoreCase));
        if (strategy is null)
        {
            _log.Warn($"Autotune profile ignored: strategy {profile.StrategyId} is not in the catalog");
            return;
        }

        _settings.StrategyId = strategy.Id;
        // The profile keeps the final (filter-transformed) line for the record,
        // but settings must hold the catalog template so every later start goes
        // through BypassArgumentBuilder exactly once (BUG-17).
        _settings.StrategyArgs = string.IsNullOrWhiteSpace(profile.TemplateArgs)
            ? strategy.Args
            : profile.TemplateArgs;
        if (!string.IsNullOrWhiteSpace(profile.Filter))
        {
            _settings.BypassFilter = profile.Filter;
        }

        _log.Info(
            $"Autotune profile reused for {profile.Network}: {strategy.Id}, {profile.SpeedMBps:0.00} MB/s; " +
            $"videoSpeed={(profile.VideoSpeed?.ToString("0.00") ?? "null")}; no re-pick needed");
        _log.Info($"Autotune profile final args: {profile.StrategyArgs}");
    }

    /// <summary>
    /// Fallback order used by the monitor: measured candidates first, then the
    /// catalog by priority. Known-bad strategies never get control of the bypass.
    /// </summary>
    private void RefreshRankedCandidates()
    {
        var ordered = new List<Strategy>();
        var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);

        try
        {
            var profile = _profiles.Load(_network.Fingerprint);
            if (profile is not null
                && string.Equals(profile.CatalogVersion, AutotuneService.CatalogVersion(), StringComparison.OrdinalIgnoreCase))
            {
                foreach (var result in profile.OrderedResults())
                {
                    var strategy = _strategies.FirstOrDefault(
                        s => string.Equals(s.Id, result.StrategyId, StringComparison.OrdinalIgnoreCase));
                    if (strategy is not null && !strategy.IsKnownBad && seen.Add(strategy.Id))
                    {
                        ordered.Add(strategy);
                    }
                }
            }
        }
        catch (Exception ex)
        {
            _log.Warn($"Monitor ranking could not read the profile: {ex.GetType().Name}: {ex.Message}");
        }

        foreach (var strategy in _strategies)
        {
            if (!strategy.IsKnownBad && seen.Add(strategy.Id))
            {
                ordered.Add(strategy);
            }
        }

        _rankedCandidates = ordered;
        _log.Info(
            "Monitor ranking: " +
            (ordered.Count == 0
                ? "нет доступных стратегий"
                : string.Join(" > ", ordered.Take(5).Select(s => s.Id)) +
                  (ordered.Count > 5 ? $" … ({ordered.Count})" : "")));
    }

    private void StartMonitor()
    {
        if (_monitor is not null)
        {
            return;
        }

        // Monitoring always measures through the loopback proxy, also in pin mode.
        EnsureMeasurementProxy();

        _monitor = new BypassMonitor(
            _log,
            () => _proxyPort,
            () => _winws.Status is WinwsStatus.On or WinwsStatus.Starting,
            () => _probing || _winws.Status is WinwsStatus.Starting,
            NetworkFingerprint.GetFresh,
            ct => OnUiAsync(() => SwitchToNextStrategyAsync(ct)),
            (network, ct) => OnUiActionAsync(() => RetuneAsync(network, ct)));
        _monitor.SnapshotChanged += OnMonitorSnapshot;
        _monitor.Start();
    }

    private async Task<T> OnUiAsync<T>(Func<Task<T>> action)
    {
        if (Dispatcher.CheckAccess())
        {
            return await action();
        }

        var pending = await Dispatcher.InvokeAsync(action);
        return await pending;
    }

    private async Task OnUiActionAsync(Func<Task> action)
    {
        if (Dispatcher.CheckAccess())
        {
            await action();
            return;
        }

        var pending = await Dispatcher.InvokeAsync(action);
        await pending;
    }

    private void OnMonitorSnapshot(object? sender, MonitorSnapshot snapshot)
    {
        if (!Dispatcher.CheckAccess())
        {
            Dispatcher.BeginInvoke(new Action(() => OnMonitorSnapshot(sender, snapshot)));
            return;
        }

        _monitorSnapshot = snapshot;
        if (snapshot.State == MonitorState.Healthy)
        {
            _monitorTried.Clear();
        }

        UpdateStatusUi();
        _ = PushStateAsync();
    }

    /// <summary>
    /// One fallback step: the next ranked strategy that was not tried in this
    /// failure episode. False means "no candidate", which makes the monitor retune.
    /// </summary>
    private async Task<bool> SwitchToNextStrategyAsync(CancellationToken ct)
    {
        if (_probing)
        {
            return false;
        }

        _monitorTried.Add(_settings.StrategyId);
        var next = _rankedCandidates.FirstOrDefault(s => !_monitorTried.Contains(s.Id));
        if (next is null)
        {
            _log.Info("MONITOR | no ranked candidate left");
            return false;
        }

        _monitorTried.Add(next.Id);
        _log.Info($"MONITOR | fallback strategy {next.Id} ({next.Name})");

        _settings.StrategyId = next.Id;
        _settings.StrategyArgs = next.Args;
        _settingsStore.Save(_settings);

        await _winws.StartAsync(_settings, ct);
        if (_winws.Status != WinwsStatus.On)
        {
            _log.Warn($"MONITOR | fallback {next.Id} did not start: {_winws.Status} | {_winws.StatusDetail}");
            UpdateStatusUi();
            await PushStateAsync();
            return false;
        }

        _settings.ActiveBypassFingerprint = _winws.ActiveFingerprint;
        _settingsStore.Save(_settings);

        _suppressStrategyChange = true;
        StrategyCombo.SelectedItem = next;
        _suppressStrategyChange = false;
        _browserDetail = $"Стратегия: {next.Name}";
        SetToast($"Обход переключён: {next.Name}");

        UpdateStatusUi();
        await PushStateAsync();
        return true;
    }

    private async Task RetuneAsync(NetworkIdentity network, CancellationToken ct)
    {
        ct.ThrowIfCancellationRequested();
        _network = network;
        _monitorTried.Clear();
        RefreshRankedCandidates();
        SetToast("Подбираю обход заново.");
        await BeginProbeAsync();
    }

    private void ApplyStartupSetting()
    {
        var (ok, error) = StartupManager.Apply(_settings.LaunchWithWindows);
        if (!ok)
        {
            _log.Warn($"Startup shortcut was not applied: {error}");
        }
    }

    private void LoadStrategies()
    {
        var path = Path.Combine(AppContext.BaseDirectory, "assets", "strategies.json");
        try
        {
            if (File.Exists(path))
            {
                var json = File.ReadAllText(path);
                var loaded = JsonSerializer.Deserialize<List<Strategy>>(json, JsonOptions);
                if (loaded is { Count: > 0 })
                {
                    _strategies = loaded
                        .OrderBy(s => s.Priority)
                        .ThenBy(s => s.Name, StringComparer.OrdinalIgnoreCase)
                        .ToList();
                    _log.Info($"Loaded {_strategies.Count} strategies from {path}");
                }
            }
            else
            {
                _log.Warn($"strategies.json not found: {path}");
            }
        }
        catch (Exception ex)
        {
            _log.Error($"Failed to load strategies from {path}", ex);
        }

        if (_strategies.Count == 0)
        {
            var defaults = AppSettings.CreateDefault();
            _strategies =
            [
                new Strategy
                {
                    Id = defaults.StrategyId,
                    Name = "fake+multisplit 568 (TS)",
                    Args = defaults.StrategyArgs,
                    Verdict = "OK",
                    Priority = 1
                }
            ];
            _log.Warn("Using built-in fallback strategy list");
        }
    }

    private void BindStrategies()
    {
        _suppressStrategyChange = true;
        StrategyCombo.ItemsSource = _strategies;

        var selected = _strategies.FirstOrDefault(
                           s => string.Equals(s.Id, _settings.StrategyId, StringComparison.OrdinalIgnoreCase))
                       ?? _strategies[0];

        StrategyCombo.SelectedItem = selected;
        _settings.StrategyId = selected.Id;
        _settings.StrategyArgs = selected.Args;
        _suppressStrategyChange = false;

        _log.Info($"Active strategy: {selected.Id} ({selected.Name}), verdict={selected.Verdict}");
    }

    private bool IsPinMode() => string.Equals(
        _settings.ProxyMode,
        AppSettings.ProxyModePin,
        StringComparison.OrdinalIgnoreCase);

    private async Task ResolvePinsAsync()
    {
        await _pinsLock.WaitAsync();
        try
        {
            await ResolvePinsCoreAsync();
        }
        finally
        {
            _pinsLock.Release();
        }
    }

    private async Task ResolvePinsCoreAsync()
    {
        try
        {
            _pins = await _ipPin.BuildPinsAsync(
                _settings.ResolveHosts,
                _settings.BlockedIps,
                _settings.DohEnabled);

            // BUG-13: when the bypass is off, the TLS probe cannot pass and the
            // service falls back to a TCP-reachable IP. That IP must be marked
            // as "TLS not verified" and re-checked after the bypass comes up.
            _pinsTlsVerified = _pins.Warning?.Contains(
                "TLS probe failed",
                StringComparison.OrdinalIgnoreCase) != true;
            if (!_pinsTlsVerified)
            {
                _log.Warn("Pins were selected by TCP fallback: TLS is not verified yet (BUG-13)");
            }

            if (_pins.HasPins)
            {
                var source = _pins.UsedDoh ? "DoH" : "системный DNS";
                _browserDetail = $"IP готовы · {_pins.Pins.Count} · {source}";
                _log.Info($"Host resolver rules: {_pins.HostResolverRules}");
            }
            else
            {
                _browserDetail = "IP не закреплены — используется системный DNS";
                _log.Warn("No IP pins were produced");
            }

            if (_pins.Warning is not null)
            {
                _log.Warn(_pins.Warning);
            }
        }
        catch (Exception ex)
        {
            _browserDetail = "Не удалось проверить IP";
            _log.Error("IP pinning failed", ex);
        }

        UpdateStatusUi();
        await PushStateAsync();
    }

    private void OnNewWindowRequested(object? sender, CoreWebView2NewWindowRequestedEventArgs args)
    {
        args.Handled = true;
        if (sender is CoreWebView2 core && Uri.TryCreate(args.Uri, UriKind.Absolute, out var uri))
        {
            core.Navigate(uri.ToString());
        }
    }

    private void OnBrowserProcessFailed(object? sender, CoreWebView2ProcessFailedEventArgs args)
    {
        _log.Error($"WebView2 process failed: {args.ProcessFailedKind}");
        Dispatcher.BeginInvoke(new Action(() =>
        {
            if (_exitRequested)
            {
                return;
            }

            _browserFailed = true;
            _browserDetail = "Браузер перестал отвечать";
            ShowOverlay(
                OverlayMode.Browser,
                "Браузер перестал отвечать",
                "Встроенный браузер остановился. Перезапустите его — видео и настройки вернутся.",
                "Перезапустить",
                "Открыть журнал");
        }));
    }

    private async Task InitializeBrowserAsync()
    {
        try
        {
            var userDataFolder = WebViewEnvironmentBuilder.GetUserDataFolder();
            _log.Info($"WebView2 user data folder: {userDataFolder}");

            var proxyServer = StartProxyForBrowser();

            var environment = await WebViewEnvironmentBuilder.CreateAsync(
                userDataFolder,
                _pins?.HostResolverRules,
                proxyServer,
                _log);

            await Browser.EnsureCoreWebView2Async(environment);

            var core = Browser.CoreWebView2;
            core.Settings.IsStatusBarEnabled = false;
            core.Settings.AreDevToolsEnabled = false;
            core.Settings.AreDefaultContextMenusEnabled = true;
            core.Settings.IsZoomControlEnabled = true;

            // Repeated InitializeBrowserAsync calls (tray restore, overlay retry)
            // reuse the same CoreWebView2. Subscribe exactly once per instance.
            if (!ReferenceEquals(_hookedCore, core))
            {
                if (_hookedCore is not null)
                {
                    _hookedCore.NavigationStarting -= OnNavigationStarting;
                    _hookedCore.NavigationCompleted -= OnNavigationCompleted;
                    _hookedCore.WebMessageReceived -= OnWebMessageReceived;
                    _hookedCore.ContainsFullScreenElementChanged -= OnContainsFullScreenElementChanged;
                    _hookedCore.NewWindowRequested -= OnNewWindowRequested;
                    _hookedCore.ProcessFailed -= OnBrowserProcessFailed;
                }

                core.NavigationStarting += OnNavigationStarting;
                core.NavigationCompleted += OnNavigationCompleted;
                core.WebMessageReceived += OnWebMessageReceived;
                core.ContainsFullScreenElementChanged += OnContainsFullScreenElementChanged;
                core.NewWindowRequested += OnNewWindowRequested;
                core.ProcessFailed += OnBrowserProcessFailed;
                _hookedCore = core;
                _scriptRegistered = false;
                _acceleratorAttached = false;
            }

            if (!_acceleratorAttached)
            {
                AttachFullScreenAccelerator();
                _acceleratorAttached = true;
            }

            if (!_scriptRegistered)
            {
                var script = LoadInjectionScript();
                if (script is not null)
                {
                    await core.AddScriptToExecuteOnDocumentCreatedAsync(script);
                    _scriptRegistered = true;
                    _log.Info("YtUnblock settings script registered");
                }
            }

            _browserInitialized = true;
            _browserFailed = false;
            _log.Info($"WebView2 runtime: {core.Environment.BrowserVersionString}");
            var startUrl = App.StartUrl ?? _settings.StartUrl;
            _log.Info($"Navigating to {startUrl}");

            Browser.Visibility = Visibility.Visible;
            core.Navigate(startUrl);

            if (!string.IsNullOrWhiteSpace(_screenshotPath))
            {
                _ = CaptureAndExitAsync(_screenshotPath);
            }
        }
        catch (Exception ex)
        {
            _log.Error("WebView2 initialization failed", ex);
            _browserInitialized = false;
            _browserFailed = true;
            ShowOverlay(
                OverlayMode.Browser,
                "Не удалось открыть YouTube",
                "Встроенный браузер не запустился. Попробуйте ещё раз или проверьте журнал.",
                "Повторить",
                "Открыть журнал");
        }
    }

    private static string? LoadInjectionScript()
    {
        try
        {
            var path = Path.Combine(AppContext.BaseDirectory, "Web", "ytunblock-inject.js");
            return File.Exists(path) ? File.ReadAllText(path) : null;
        }
        catch
        {
            return null;
        }
    }

    /// <summary>
    /// Starts the loopback CONNECT proxy before WebView2 exists and returns the
    /// --proxy-server value. Null means the legacy pinning mode (or a failed start,
    /// in which case the app keeps working with host-resolver-rules).
    /// </summary>
    private string? StartProxyForBrowser()
    {
        var pinMode = string.Equals(
            _settings.ProxyMode,
            AppSettings.ProxyModePin,
            StringComparison.OrdinalIgnoreCase);

        if (pinMode)
        {
            _log.Info(
                "Browser network mode: pin (host-resolver-rules); " +
                $"loopback proxy 127.0.0.1:{_proxyPort?.ToString() ?? "unavailable"} is kept for downloads and monitoring");
            return null;
        }

        _proxy ??= new LocalProxyServer(_log, _ipPin, _settings.BlockedIps, _settings);

        if (!_proxy.IsRunning)
        {
            try
            {
                _proxy.Start();
            }
            catch (Exception ex)
            {
                _log.Error("Local proxy could not start; falling back to IP pinning", ex);
                StopProxy();
                _browserDetail = "Локальный прокси не запустился";
                return null;
            }
        }

        _log.Info($"Browser network mode: proxy 127.0.0.1:{_proxy.Port}");
        _proxyPort = _proxy.Port;
        return $"http://127.0.0.1:{_proxy.Port}";
    }

    private void StopProxy()
    {
        if (_proxy is null)
        {
            return;
        }

        try
        {
            _proxy.Dispose();
        }
        catch (Exception ex)
        {
            _log.Warn($"Proxy stop failed: {ex.GetType().Name}: {ex.Message}");
        }
        finally
        {
            _proxy = null;
            _proxyPort = null;
        }
    }

    private void OnNavigationStarting(object? sender, CoreWebView2NavigationStartingEventArgs e)
    {
        _navigationCompleted = false;
        if (_overlayMode == OverlayMode.Connection)
        {
            OverlayPrimaryButton.IsEnabled = false;
        }
    }

    private async void OnNavigationCompleted(object? sender, CoreWebView2NavigationCompletedEventArgs e)
    {
        _navigationCompleted = true;
        OverlayPrimaryButton.IsEnabled = true;

        var currentSource = Browser.CoreWebView2?.Source ?? "";
        if (_media.IsRunning
            && currentSource.StartsWith($"http://127.0.0.1:{_media.Port}/", StringComparison.OrdinalIgnoreCase))
        {
            _browserFailed = false;
            _browserDetail = "Локальный плеер";
            _technicalDetail = $"Local player: {currentSource}";
            _log.Info(_technicalDetail);
            StartOverlay.Visibility = Visibility.Collapsed;
            UpdateStatusUi();
            return;
        }

        if (e.IsSuccess)
        {
            _browserFailed = false;
            _navAttempt = 0;
            _browserDetail = "YouTube загружен";
            _technicalDetail = $"Navigation OK: {Browser.CoreWebView2?.Source ?? ""}";
            _log.Info(_technicalDetail);

            if (_overlayMode == OverlayMode.Connection)
            {
                HideOverlay(showBrowser: true);
            }

            StartOverlay.Visibility = Visibility.Collapsed;
            UpdateStatusUi();
            await PushStateAsync();

            if (_pendingOpenSettings)
            {
                _ = TryOpenSettingsAsync(attempts: 3);
            }

            return;
        }

        _browserFailed = true;
        _technicalDetail = $"{(Browser.CoreWebView2?.Source ?? "")} -> {e.WebErrorStatus}";
        _log.Warn($"Navigation failed: {_technicalDetail}");
        var human = HumanConnectionFailure(e.WebErrorStatus);
        _browserDetail = human;
        UpdateStatusUi();
        await PushStateAsync();

        // Automatic recovery: 2 s, 5 s, 10 s. The page is still here, so the user
        // sees "Пробую снова" instead of a dead end.
        if (_navAttempt < 3 && !IsScreenshotMode())
        {
            _navAttempt++;
            var delay = _navAttempt switch
            {
                1 => 2,
                2 => 5,
                _ => 10
            };

            ShowOverlay(
                OverlayMode.Connection,
                "Нет связи с YouTube",
                $"Пробую открыть ещё раз. Попытка {_navAttempt} из 3.",
                "Повторить",
                "Подобрать заново",
                showSecondary: false,
                showTertiary: false,
                showDetails: false);
            OverlayPrimaryButton.IsEnabled = false;

            _navRetryCts?.Cancel();
            _navRetryCts?.Dispose();
            _navRetryCts = new CancellationTokenSource();
            var token = _navRetryCts.Token;
            try
            {
                await Task.Delay(TimeSpan.FromSeconds(delay), token);
                token.ThrowIfCancellationRequested();
                if (_browserFailed && Browser.CoreWebView2 is not null)
                {
                    _log.Info($"Automatic navigation retry {_navAttempt}/3");
                    Browser.CoreWebView2.Navigate(_settings.StartUrl);
                }
            }
            catch (OperationCanceledException)
            {
                // A manual action superseded the automatic retry.
            }

            return;
        }

        ShowOverlay(
            OverlayMode.Connection,
            "Нет связи с YouTube",
            $"{human} Автоматические попытки закончились.",
            "Повторить",
            "Подобрать заново");
    }

    private static string HumanConnectionFailure(CoreWebView2WebErrorStatus status) => status switch
    {
        CoreWebView2WebErrorStatus.HostNameNotResolved =>
            "Не удалось найти адрес YouTube. Проверьте подключение и попробуйте снова.",
        CoreWebView2WebErrorStatus.ServerUnreachable or CoreWebView2WebErrorStatus.Disconnected =>
            "Сервер YouTube не отвечает. Возможно, обход не сработал.",
        CoreWebView2WebErrorStatus.Timeout =>
            "YouTube не ответил вовремя. Попробуйте другой обход или повторите.",
        CoreWebView2WebErrorStatus.ConnectionAborted
            or CoreWebView2WebErrorStatus.ConnectionReset
            or CoreWebView2WebErrorStatus.Disconnected
            or CoreWebView2WebErrorStatus.CannotConnect =>
            "Соединение с YouTube прервалось. Возможно, IP перестал отвечать.",
        _ =>
            "Страница не открылась. Попробуйте ещё раз или подберите другой обход."
    };

    private async void OnWebMessageReceived(object? sender, CoreWebView2WebMessageReceivedEventArgs e)
    {
        try
        {
            if (!IsYouTubeSource(e.Source))
            {
                return;
            }

            using var document = JsonDocument.Parse(e.WebMessageAsJson);
            var root = document.RootElement;
            if (!root.TryGetProperty("type", out var typeElement))
            {
                return;
            }

            switch (typeElement.GetString())
            {
                case "ytunblock:hello":
                    await PushStateAsync();
                    if (_pendingOpenSettings)
                    {
                        await TryOpenSettingsAsync(attempts: 1);
                    }

                    _ = MaybeShowSignInPromptAsync();
                    break;

                case "ytunblock:set":
                    await HandleSetAsync(root);
                    break;

                case "ytunblock:action":
                    await HandleActionAsync(root);
                    break;

                case "ytunblock:deferred":
                    await HandleDeferredAsync(root);
                    break;

                case "ytunblock:download":
                    await HandleDownloadAsync(root);
                    break;

                case "ytunblock:boot":
                    _log.Info("In-page script booted");
                    break;

                case "ytunblock:ready":
                    _log.Info("In-page script ready");
                    _ = MaybeShowSignInPromptAsync();
                    break;

                case "ytunblock:scriptError":
                    _log.Warn($"In-page script error: {root.GetProperty("message").GetString()}");
                    break;
            }
        }
        catch (Exception ex)
        {
            _log.Warn($"In-page message ignored: {ex.GetType().Name}: {ex.Message}");
        }
    }

    private static bool IsYouTubeSource(string source)
    {
        return Uri.TryCreate(source, UriKind.Absolute, out var uri)
               && (uri.Host.Equals("youtube.com", StringComparison.OrdinalIgnoreCase)
                   || uri.Host.EndsWith(".youtube.com", StringComparison.OrdinalIgnoreCase));
    }

    private async Task HandleSetAsync(JsonElement root)
    {
        if (!root.TryGetProperty("key", out var keyElement))
        {
            return;
        }

        var key = keyElement.GetString();
        if (string.IsNullOrWhiteSpace(key))
        {
            return;
        }

        if (key == "strategyId")
        {
            if (!root.TryGetProperty("value", out var idElement))
            {
                return;
            }

            var id = idElement.GetString();
            var strategy = _strategies.FirstOrDefault(
                s => string.Equals(s.Id, id, StringComparison.OrdinalIgnoreCase));
            if (strategy is null)
            {
                return;
            }

            _settings.StrategyId = strategy.Id;
            _settings.StrategyArgs = strategy.Args;
            _settingsStore.Save(_settings);

            _suppressStrategyChange = true;
            StrategyCombo.SelectedItem = strategy;
            _suppressStrategyChange = false;

            _log.Info($"Strategy selected in page: {strategy.Id} ({strategy.Name})");

            if (_winws.Status is WinwsStatus.On or WinwsStatus.Starting)
            {
                await _winws.StopAsync();
                await _winws.StartAsync(_settings);
                _settings.ActiveBypassFingerprint = _winws.ActiveFingerprint;
                _settingsStore.Save(_settings);
            }

            SetToast($"Стратегия: {strategy.Name}");
            UpdateStatusUi();
            await PushStateAsync();
            return;
        }

        if (key == "bypassEnabled")
        {
            if (!root.TryGetProperty("value", out var enabledElement)
                || enabledElement.ValueKind is not (JsonValueKind.True or JsonValueKind.False))
            {
                return;
            }

            if (enabledElement.GetBoolean())
            {
                await StartBypassAsync(reloadPage: _browserInitialized, quiet: true);
            }
            else
            {
                await _winws.StopAsync();
                _settings.ActiveBypassFingerprint = "";
                _settingsStore.Save(_settings);
                SetToast("Обход выключен");
            }

            UpdateStatusUi();
            await PushStateAsync();
            return;
        }

        if (key is "autoDownloadQuality" or "autoDownloadMaxMB")
        {
            if (!root.TryGetProperty("value", out var numberElement)
                || numberElement.ValueKind != JsonValueKind.Number
                || !numberElement.TryGetInt32(out var number))
            {
                return;
            }

            if (key == "autoDownloadQuality")
            {
                if (number is not (360 or 720 or 1080))
                {
                    return;
                }

                _settings.AutoDownloadQuality = number;
                _settingsStore.Save(_settings);
                _log.Info($"Setting autoDownloadQuality = {number}");
                SetToast($"Автоматически скачиваю в {number}p.");
            }
            else
            {
                _settings.AutoDownloadMaxMB = ClampMaxMb(number);
                _settingsStore.Save(_settings);
                _log.Info($"Setting autoDownloadMaxMB = {_settings.AutoDownloadMaxMB}");
                SetToast($"Лимит автоматической загрузки: {_settings.AutoDownloadMaxMB} МБ.");
            }

            await PushStateAsync();
            return;
        }

        if (key == "updateFeedUrl")
        {
            if (!root.TryGetProperty("value", out var urlElement)
                || urlElement.ValueKind != JsonValueKind.String)
            {
                return;
            }

            var rawUrl = (urlElement.GetString() ?? "").Trim();
            if (rawUrl.Length > 2048
                || (rawUrl.Length > 0 && !UpdateService.TryValidateFeedUrl(rawUrl, out _)))
            {
                SetToast("Адрес обновлений должен начинаться с http:// или https://.");
                _log.Warn("Setting updateFeedUrl rejected: invalid URL");
                await PushStateAsync();
                return;
            }

            _settings.UpdateFeedUrl = rawUrl;
            _settingsStore.Save(_settings);
            // Never log the URL itself: it may contain a token.
            _log.Info(rawUrl.Length > 0
                ? "Setting updateFeedUrl = custom"
                : "Setting updateFeedUrl cleared (build default is used)");
            SetToast(rawUrl.Length > 0
                ? "Источник обновлений сохранён."
                : "Источник обновлений сброшен к значению из сборки.");
            UpdateStatusUi();
            await PushStateAsync();
            return;
        }

        if (!root.TryGetProperty("value", out var valueElement)
            || valueElement.ValueKind is not (JsonValueKind.True or JsonValueKind.False))
        {
            return;
        }

        var value = valueElement.GetBoolean();
        switch (key)
        {
            case "dohEnabled":
                _settings.DohEnabled = value;
                _settingsStore.Save(_settings);
                await ResolvePinsAsync();
                SetToast("IP обновятся после перезапуска.");
                break;

            case "launchWithWindows":
            {
                var (ok, error) = StartupManager.Apply(value);
                if (!ok)
                {
                    _log.Warn($"Startup shortcut failed: {error}");
                    SetToast("Не удалось изменить автозапуск.");
                    break;
                }

                _settings.LaunchWithWindows = value;
                _settingsStore.Save(_settings);
                SetToast(value ? "YtUnblock будет запускаться с Windows." : "Автозапуск выключен.");
                break;
            }

            case "minimizeToTray":
                _settings.MinimizeToTray = value;
                _settingsStore.Save(_settings);
                ApplyTraySetting();
                SetToast(value ? "Окно будет сворачиваться в трей." : "Трей выключен.");
                break;

            case "autoStartBypass":
                _settings.AutoStartBypass = value;
                _settingsStore.Save(_settings);
                SetToast("Применится при следующем запуске.");
                break;

            case "autoDownloadDeferred":
                _settings.AutoDownloadDeferred = value;
                _settingsStore.Save(_settings);
                _log.Info($"Setting autoDownloadDeferred = {value}");
                SetToast(value
                    ? "Отложенные будут скачиваться автоматически."
                    : "Автоматическое скачивание выключено.");
                break;

            case "deleteWatchedDownloads":
                _settings.DeleteWatchedDownloads = value;
                _settingsStore.Save(_settings);
                _log.Info($"Setting deleteWatchedDownloads = {value}");
                SetToast(value
                    ? "Просмотренные видео будут удаляться с компьютера."
                    : "Скачанные файлы останутся после просмотра.");
                break;

            case "offerBrowserSignIn":
                _settings.OfferBrowserSignIn = value;
                _settingsStore.Save(_settings);
                _log.Info($"Setting offerBrowserSignIn = {value}");
                if (!value)
                {
                    _signInPromptDismissedThisRun = true;
                    _ = HideSignInPromptAsync();
                    SetToast("Предложение входа при запуске выключено.");
                }
                else
                {
                    SetToast("Предложение входа при запуске включено.");
                }

                break;
        }

        UpdateStatusUi();
        await PushStateAsync();
    }

    private async Task HandleActionAsync(JsonElement root)
    {
        if (!root.TryGetProperty("action", out var actionElement))
        {
            return;
        }

        switch (actionElement.GetString())
        {
            case "repick":
                await BeginProbeAsync();
                break;

            case "checkPins":
                await ResolvePinsAsync();
                SetToast("IP проверены. Новые адреса применятся после перезапуска.");
                break;

            case "speedTest":
                await MeasureSpeedAsync();
                break;

            case "openLogs":
                OpenLogs();
                break;

            case "importBrowser":
                await ImportBrowserAsync(ReadString(root, "browser"));
                break;

            case "importFirefox":
                await ImportBrowserAsync("firefox");
                break;

            case "checkUpdate":
                // Manual check only; runs in the background so the message pump stays free.
                _ = CheckForUpdatesAsync();
                break;
        }
    }

    /// <summary>
    /// Manual update flow shared by the settings button and the tray menu. All failures are
    /// handled inside UpdateService (dialog + log); this wrapper only guards against the unexpected.
    /// </summary>
    private async Task CheckForUpdatesAsync()
    {
        if (_exitRequested || _cleanupDone)
        {
            return;
        }

        try
        {
            await _updates.CheckAndUpdateAsync(this, _settings, PostUpdateStatus, _updateCts.Token);
        }
        catch (Exception ex)
        {
            _log.Error("Update check failed unexpectedly", ex);
        }
    }

    /// <summary>Pushes the updater status line into the in-page about section.</summary>
    private void PostUpdateStatus(string text)
    {
        if (string.IsNullOrEmpty(text))
        {
            return;
        }

        if (Dispatcher.CheckAccess())
        {
            if (!_exitRequested && !_cleanupDone)
            {
                _ = PostUpdateStatusAsync(text);
            }

            return;
        }

        Dispatcher.BeginInvoke(new Action(() =>
        {
            if (!_exitRequested && !_cleanupDone)
            {
                _ = PostUpdateStatusAsync(text);
            }
        }));
    }

    private async Task PostUpdateStatusAsync(string text)
    {
        try
        {
            var core = Browser.CoreWebView2;
            if (core is null)
            {
                return;
            }

            var literal = JsonSerializer.Serialize(text);
            await core.ExecuteScriptAsync($"window.__ytubUpdateStatus&&window.__ytubUpdateStatus({literal});");
        }
        catch (Exception ex)
        {
            _log.Warn($"Update status dispatch failed: {ex.GetType().Name}: {ex.Message}");
        }
    }

    private async Task HandleDeferredAsync(JsonElement root)
    {
        if (!root.TryGetProperty("op", out var opElement))
        {
            return;
        }

        switch (opElement.GetString())
        {
            case "add":
            {
                if (!TryReadDeferredVideo(root, out var video))
                {
                    return;
                }

                var item = _deferred.Add(video);
                _log.Info($"Deferred: added {item.VideoId} \"{item.Title}\"");
                if (_settings.AutoDownloadDeferred)
                {
                    StartAutoDownload(item, userInitiated: false);
                }

                await PushStateAsync();
                break;
            }

            case "retry":
            {
                if (!TryGetVideoId(root, out var retryId))
                {
                    return;
                }

                var video = _deferred.Snapshot()
                    .FirstOrDefault(entry => string.Equals(entry.VideoId, retryId, StringComparison.Ordinal));
                if (video is null)
                {
                    return;
                }

                _log.Info($"Deferred: retry download requested for {retryId}");
                StartAutoDownload(video, userInitiated: true);
                await PushStateAsync();
                break;
            }

            case "remove":
            {
                if (!TryGetVideoId(root, out var videoId) || !_deferred.Remove(videoId))
                {
                    return;
                }

                _log.Info($"Deferred: removed manually {videoId}");
                await PushStateAsync();
                break;
            }

            case "restore":
            {
                if (!TryReadDeferredVideo(root, out var video))
                {
                    return;
                }

                _deferred.Restore(video);
                _deferredEvent = null;
                _log.Info($"Deferred: restored {video.VideoId}");
                await PushStateAsync();
                break;
            }

            case "progress":
            {
                if (!TryGetVideoId(root, out var videoId))
                {
                    return;
                }

                var duration = ReadDouble(root, "durationSec");
                if (duration <= 0)
                {
                    return;
                }

                // positionSec is only the resume point. watchedSec is the time the
                // page actually played (seeks do not add to it), and "ended" is
                // the media element's natural end event. A seek to >=90% therefore
                // never marks a video as watched.
                var position = Math.Max(0, ReadDouble(root, "positionSec"));
                var watched = Math.Max(0, ReadDouble(root, "watchedSec"));
                var ended = root.TryGetProperty("ended", out var endedElement)
                            && endedElement.ValueKind == JsonValueKind.True;
                if (_deferred.RecordProgress(videoId, position, watched, duration, out var removed, ended)
                    && removed is not null)
                {
                    var deleted = 0;
                    var keptFiles = false;
                    var downloadCount = _downloads.Snapshot()
                        .Count(item => string.Equals(item.VideoId, removed.VideoId, StringComparison.Ordinal));
                    if (downloadCount > 0)
                    {
                        // Never delete local media silently: only after the user
                        // explicitly confirms while the setting is enabled.
                        if (_settings.DeleteWatchedDownloads
                            && !IsScreenshotMode()
                            && ConfirmDeleteWatchedFiles(removed, downloadCount))
                        {
                            deleted = _downloads.DeleteAllForVideo(removed.VideoId);
                            _log.Info(
                                $"Deferred: watched video {removed.VideoId}; " +
                                $"downloads deleted after confirmation: {deleted}");
                        }
                        else
                        {
                            keptFiles = true;
                            _log.Info(
                                $"Deferred: watched video {removed.VideoId}; " +
                                $"downloads kept ({downloadCount} entr(y/ies), " +
                                $"setting deleteWatchedDownloads={_settings.DeleteWatchedDownloads})");
                        }
                    }
                    else
                    {
                        _log.Info($"Deferred: watched video {removed.VideoId}; no local downloads");
                    }

                    _deferredEvent = new DeferredEvent("watched", removed, DateTime.UtcNow, deleted > 0, keptFiles);
                    _log.Info($"Deferred: auto-removed watched video {removed.VideoId}");
                }

                await PushStateAsync();
                break;
            }

            case "open":
            {
                if (!TryGetVideoId(root, out var videoId) || Browser.CoreWebView2 is null)
                {
                    return;
                }

                _log.Info($"Deferred: opening {videoId} in the same window");
                Browser.CoreWebView2.Navigate($"https://www.youtube.com/watch?v={videoId}");
                break;
            }

            case "sync":
                await PushStateAsync();
                break;
        }
    }

    private static bool ConfirmDeleteWatchedFiles(DeferredVideo video, int filesCount)
    {
        var title = string.IsNullOrWhiteSpace(video.Title) ? video.VideoId : Trim(video.Title, 80);
        var result = System.Windows.MessageBox.Show(
            $"Видео «{title}» просмотрено.\n\nУдалить скачанные файлы этого видео с компьютера ({filesCount})?",
            "YtUnblock",
            MessageBoxButton.YesNo,
            MessageBoxImage.Question,
            MessageBoxResult.No);
        return result == MessageBoxResult.Yes;
    }

    /// <summary>
    /// Starts the automatic 720p-like download for a deferred video unless the file of
    /// the configured quality is already here or the same video is being downloaded.
    /// </summary>
    private bool StartAutoDownload(DeferredVideo video, bool userInitiated)
    {
        var quality = NormalizeQuality(_settings.AutoDownloadQuality);
        if (_downloads.HasReady(video.VideoId, quality))
        {
            _log.Info($"Auto download skipped, {quality}p is already on disk: {video.VideoId}");
            return false;
        }

        if (_downloads.IsBusyFor(video.VideoId))
        {
            _log.Info($"Auto download skipped, this video is already downloading: {video.VideoId}");
            return false;
        }

        var maxMb = ClampMaxMb(_settings.AutoDownloadMaxMB);
        var started = _downloads.Start(
            video.VideoId,
            video.Title,
            video.Channel,
            quality,
            _proxyPort,
            out var message,
            auto: true,
            maxSizeMb: maxMb);

        if (started)
        {
            _log.Info($"Auto download queued: {video.VideoId} {quality}p, limit {maxMb} MB");
            SetToast($"Скачиваю {quality}p: {Trim(video.Title, 70)}");
        }
        else
        {
            _log.Info($"Auto download not started for {video.VideoId}: {message}");
            if (userInitiated)
            {
                SetToast(message);
            }
        }

        return started;
    }

    private static int NormalizeQuality(int quality) => quality switch
    {
        360 or 720 or 1080 => quality,
        _ => 720
    };

    private static int ClampMaxMb(int value) => Math.Clamp(value, 50, 20_000);

    private async Task HandleDownloadAsync(JsonElement root)
    {
        if (!root.TryGetProperty("op", out var opElement))
        {
            return;
        }

        switch (opElement.GetString())
        {
            case "start":
            {
                if (!TryReadDownloadRequest(root, out var video, out var quality))
                {
                    SetToast("Не удалось определить видео для скачивания.");
                    return;
                }

                var started = _downloads.Start(
                    video.VideoId,
                    video.Title,
                    video.Channel,
                    quality,
                    _proxyPort,
                    out var message);

                SetToast(started ? $"Скачиваю {quality}p: {Trim(video.Title, 70)}" : message);
                await PushStateAsync();
                break;
            }

            case "cancel":
            {
                if (!TryGetDownloadId(root, out var id))
                {
                    return;
                }

                _downloads.Cancel(id);
                SetToast("Загрузка остановлена. Можно продолжить позже.");
                await PushStateAsync();
                break;
            }

            case "resume":
            {
                if (!TryGetDownloadId(root, out var id))
                {
                    return;
                }

                var resumed = _downloads.Resume(id, _proxyPort, out var message);
                SetToast(resumed ? "Продолжаю загрузку." : message);
                await PushStateAsync();
                break;
            }

            case "delete":
            {
                if (!TryGetDownloadId(root, out var id))
                {
                    return;
                }

                if (_downloads.Delete(id, out var message))
                {
                    SetToast("Файл удалён с компьютера.");
                }
                else
                {
                    SetToast(message);
                }

                await PushStateAsync();
                break;
            }

            case "open":
            {
                if (!TryGetDownloadId(root, out var id))
                {
                    return;
                }

                OpenDownloadedFile(id);
                break;
            }

            case "sync":
                await PushStateAsync();
                break;
        }
    }

    private void OpenDownloadedFile(string id)
    {
        var item = _downloads.Find(id);
        if (item is null || item.Status != DownloadItem.StatusReady || !File.Exists(item.FilePath))
        {
            SetToast("Файл не найден. Скачайте видео заново.");
            return;
        }

        var core = Browser.CoreWebView2;
        if (core is null)
        {
            SetToast("Плеер ещё не готов.");
            return;
        }

        try
        {
            if (!_media.IsRunning)
            {
                _media.Start();
            }

            var url = _media.PlayerUrl(item.Id);
            _log.Info($"Downloads: opening local player {url} for {item.Id}");
            core.Navigate(url);
        }
        catch (Exception ex)
        {
            _log.Error("Local player could not open", ex);
            SetToast("Не удалось открыть локальный плеер.");
        }
    }

    private static bool TryReadDownloadRequest(
        JsonElement root,
        out DownloadVideoInfo video,
        out int quality)
    {
        video = new DownloadVideoInfo();
        quality = 0;

        if (!root.TryGetProperty("video", out var source) || source.ValueKind != JsonValueKind.Object)
        {
            return false;
        }

        if (!source.TryGetProperty("videoId", out var idElement))
        {
            return false;
        }

        var videoId = idElement.GetString();
        if (string.IsNullOrWhiteSpace(videoId) || !IsSafeVideoId(videoId))
        {
            return false;
        }

        if (!root.TryGetProperty("quality", out var qualityElement)
            || qualityElement.ValueKind != JsonValueKind.Number
            || !qualityElement.TryGetInt32(out quality))
        {
            return false;
        }

        if (quality is not (360 or 720 or 1080))
        {
            return false;
        }

        video = new DownloadVideoInfo
        {
            VideoId = videoId,
            Title = Trim(ReadString(source, "title"), 300),
            Channel = Trim(ReadString(source, "channel"), 160)
        };
        return true;
    }

    private static bool TryGetDownloadId(JsonElement root, out string id)
    {
        id = "";
        if (!root.TryGetProperty("id", out var idElement))
        {
            return false;
        }

        var value = idElement.GetString();
        if (string.IsNullOrWhiteSpace(value) || value.Length > 48)
        {
            return false;
        }

        if (!value.All(c => char.IsLetterOrDigit(c) || c is '-' or '_'))
        {
            return false;
        }

        id = value;
        return true;
    }

    private void OnDownloadsChanged()
    {
        try
        {
            Dispatcher.BeginInvoke(new Action(() =>
            {
                if (!_browserInitialized)
                {
                    return;
                }

                _ = PushStateAsync();
            }));
        }
        catch (Exception ex)
        {
            _log.Warn($"Download state dispatch failed: {ex.Message}");
        }
    }

    private void OnDownloadFinished(DownloadItem item)
    {
        try
        {
            Dispatcher.BeginInvoke(new Action(() =>
            {
                SetToast(item.Status == DownloadItem.StatusReady
                    ? $"Скачано: {Trim(item.Title, 70)}"
                    : $"Не удалось скачать: {Trim(item.Error, 120)}");
            }));
        }
        catch (Exception ex)
        {
            _log.Warn($"Download finish dispatch failed: {ex.Message}");
        }
    }

    private sealed class DownloadVideoInfo
    {
        public string VideoId { get; init; } = "";
        public string Title { get; init; } = "";
        public string Channel { get; init; } = "";
    }

    private static bool TryGetVideoId(JsonElement root, out string videoId)
    {
        videoId = "";
        if (!root.TryGetProperty("videoId", out var idElement))
        {
            return false;
        }

        var value = idElement.GetString();
        if (string.IsNullOrWhiteSpace(value) || !IsSafeVideoId(value))
        {
            return false;
        }

        videoId = value;
        return true;
    }

    private static bool TryReadDeferredVideo(JsonElement root, out DeferredVideo video)
    {
        video = new DeferredVideo();
        if (!root.TryGetProperty("video", out var source) || source.ValueKind != JsonValueKind.Object)
        {
            return false;
        }

        if (!source.TryGetProperty("videoId", out var idElement))
        {
            return false;
        }

        var videoId = idElement.GetString();
        if (string.IsNullOrWhiteSpace(videoId) || !IsSafeVideoId(videoId))
        {
            return false;
        }

        var title = ReadString(source, "title");
        var channel = ReadString(source, "channel");
        var thumbnail = ReadString(source, "thumbnailUrl");
        if (!Uri.TryCreate(thumbnail, UriKind.Absolute, out var thumbUri)
            || thumbUri.Scheme is not ("http" or "https"))
        {
            thumbnail = $"https://i.ytimg.com/vi/{videoId}/mqdefault.jpg";
        }

        video = new DeferredVideo
        {
            VideoId = videoId,
            Title = Trim(title, 300),
            Channel = Trim(channel, 160),
            ThumbnailUrl = thumbnail,
            DurationSec = Math.Clamp(ReadDouble(source, "durationSec"), 0, 24 * 60 * 60),
            LastPositionSec = Math.Clamp(ReadDouble(source, "lastPositionSec"), 0, 24 * 60 * 60),
            WatchedSec = Math.Clamp(ReadDouble(source, "watchedSec"), 0, 24 * 60 * 60),
            AddedAt = DateTimeOffset.UtcNow
        };
        return true;
    }

    private static string ReadString(JsonElement source, string name)
    {
        return source.TryGetProperty(name, out var element) && element.ValueKind == JsonValueKind.String
            ? element.GetString() ?? ""
            : "";
    }

    private static double ReadDouble(JsonElement source, string name)
    {
        if (!source.TryGetProperty(name, out var element))
        {
            return 0;
        }

        if (element.ValueKind == JsonValueKind.Number && element.TryGetDouble(out var number))
        {
            return double.IsFinite(number) ? number : 0;
        }

        return element.ValueKind == JsonValueKind.String
               && double.TryParse(element.GetString(), out var parsed)
               && double.IsFinite(parsed)
            ? parsed
            : 0;
    }

    private static string Trim(string value, int max)
    {
        var text = (value ?? "").Replace("\r", " ").Replace("\n", " ").Trim();
        return text.Length <= max ? text : text[..max];
    }

    private static bool IsSafeVideoId(string value)
    {
        return value.Length is >= 6 and <= 32
               && value.All(c => char.IsLetterOrDigit(c) || c is '-' or '_');
    }

    /// <summary>
    /// Imports Google/YouTube cookies from a local browser (or Auto = the browser with
    /// the most usable cookies) into WebView2. Reading and decryption run on a worker
    /// thread; CookieManager calls resume on the UI thread. Values are never logged.
    /// </summary>
    private async Task ImportBrowserAsync(string? browserId)
    {
        var core = Browser.CoreWebView2;
        if (!_browserInitialized || core is null)
        {
            SetToast("Сначала дождитесь загрузки YouTube.");
            return;
        }

        if (_browserImportBusy)
        {
            return;
        }

        _browserImportBusy = true;
        var requested = BrowserCookieImporter.Resolve(browserId);
        try
        {
            SetToast(requested.IsAuto ? "Читаю cookies браузеров…" : $"Читаю cookies {requested.DisplayName}…");
            var result = await BrowserCookieImporter.ImportAsync(core, requested.Id, _log);
            if (result.Success)
            {
                _log.Info(
                    $"Browser sign-in import: {result.Imported} cookies from {result.BrowserName} " +
                    $"(undecrypted {result.Undecrypted}, skipped {result.Skipped}); reloading YouTube");
                _signInPromptDismissedThisRun = true;
                SetToast($"Cookies импортированы ({result.Imported}). Обновляю YouTube…");
                await ReportBrowserImportResultAsync(core, result);
                await HideSignInPromptAsync();
                core.Navigate("https://www.youtube.com/");
            }
            else
            {
                SetToast(result.Message);
                await ReportBrowserImportResultAsync(core, result);
            }
        }
        catch (Exception ex)
        {
            _log.Error("Browser cookie import failed", ex);
            const string failure = "Не удалось прочитать cookies браузера. Подробности в журнале.";
            SetToast(failure);
            await ReportBrowserImportResultAsync(core, new BrowserImportResult(
                false, requested.Id, requested.DisplayName, 0, 0, 0, 0, "", failure));
        }
        finally
        {
            _browserImportBusy = false;
        }

        await PushStateAsync();
    }

    /// <summary>Backward-compatible entry point for the old Firefox-only action.</summary>
    private Task ImportFirefoxAsync()
    {
        return ImportBrowserAsync("firefox");
    }

    /// <summary>
    /// Auth cookies that only appear after a successful YouTube/Google sign-in. Weak
    /// identifiers that anonymous visitors also receive (PREF, VISITOR_INFO1_LIVE,
    /// YSC, CONSENT, NID) are deliberately not in this set. Cookie values are only
    /// checked for emptiness and never logged.
    /// </summary>
    private static readonly HashSet<string> AuthCookieNames = new(StringComparer.OrdinalIgnoreCase)
    {
        "LOGIN_INFO",
        "SAPISID",
        "__Secure-1PAPISID",
        "__Secure-3PAPISID",
        "__Secure-1PSID",
        "__Secure-3PSID",
        "__Secure-1PSIDTS",
        "__Secure-3PSIDTS"
    };

    private static async Task<bool> IsYouTubeSignedInAsync(CoreWebView2 core)
    {
        foreach (var uri in new[] { "https://www.youtube.com/", "https://www.google.com/" })
        {
            try
            {
                var cookies = await core.CookieManager.GetCookiesAsync(uri);
                foreach (var cookie in cookies)
                {
                    if (AuthCookieNames.Contains(cookie.Name) && !string.IsNullOrEmpty(cookie.Value))
                    {
                        return true;
                    }
                }
            }
            catch
            {
                // A cookie query failure must not crash the startup flow.
            }
        }

        return false;
    }

    /// <summary>
    /// Offers browser cookie import once per app run when YouTube is loaded, the window
    /// is actually visible (not minimized / tray), the user is not signed in, the
    /// OfferBrowserSignIn setting is on and at least one browser profile was found.
    /// "Позже" and "Больше не предлагать" both end the offer for this run; the latter
    /// also saves OfferBrowserSignIn=false.
    /// </summary>
    private async Task MaybeShowSignInPromptAsync()
    {
        if (_signInPromptChecking || _signInPromptShownThisRun || _signInPromptDismissedThisRun)
        {
            return;
        }

        if (!_settings.OfferBrowserSignIn || _exitRequested || !_browserInitialized || _browserFailed || !_navigationCompleted)
        {
            return;
        }

        if (!IsVisible
            || WindowState == WindowState.Minimized
            || _overlayMode != OverlayMode.None
            || StartOverlay.Visibility == Visibility.Visible)
        {
            return;
        }

        var core = Browser.CoreWebView2;
        if (core is null)
        {
            return;
        }

        var source = core.Source ?? "";
        if (!Uri.TryCreate(source, UriKind.Absolute, out var uri)
            || !(uri.Host.Equals("youtube.com", StringComparison.OrdinalIgnoreCase)
                 || uri.Host.EndsWith(".youtube.com", StringComparison.OrdinalIgnoreCase)))
        {
            return;
        }

        _signInPromptChecking = true;
        try
        {
            if (await IsYouTubeSignedInAsync(core))
            {
                _log.Info("Startup sign-in offer skipped: user is already signed in");
                _signInPromptDismissedThisRun = true;
                return;
            }

            if (!_settings.OfferBrowserSignIn || !IsVisible || WindowState == WindowState.Minimized || _exitRequested)
            {
                return;
            }

            var browsers = await Task.Run(() => BrowserCookieImporter.DetectInstalledBrowsers());
            if (browsers.Count == 0)
            {
                _log.Info("Startup sign-in offer skipped: no browser profiles with cookies found");
                _signInPromptDismissedThisRun = true;
                return;
            }

            if (!_settings.OfferBrowserSignIn
                || !IsVisible
                || WindowState == WindowState.Minimized
                || _exitRequested
                || _overlayMode != OverlayMode.None)
            {
                return;
            }

            var payload = JsonSerializer.Serialize(browsers.Select(b => new { id = b.Id, name = b.DisplayName }));
            var shown = await core.ExecuteScriptAsync(
                $"window.__ytubShowSignInPrompt&&window.__ytubShowSignInPrompt({payload})");
            if (shown.Contains("shown", StringComparison.Ordinal))
            {
                _signInPromptShownThisRun = true;
                _log.Info($"Startup sign-in offer shown ({browsers.Count} browser(s) with profiles)");
            }
            else if (shown.Contains("dismissed", StringComparison.Ordinal))
            {
                _signInPromptDismissedThisRun = true;
            }
        }
        catch (Exception ex)
        {
            _log.Warn($"Startup sign-in offer failed: {ex.GetType().Name}");
        }
        finally
        {
            _signInPromptChecking = false;
        }
    }

    private async Task HideSignInPromptAsync()
    {
        try
        {
            var core = Browser.CoreWebView2;
            if (core is not null)
            {
                await core.ExecuteScriptAsync("window.__ytubHideSignInPrompt&&window.__ytubHideSignInPrompt()");
            }
        }
        catch
        {
            // The page may be navigating; nothing to hide then.
        }
    }

    private static async Task ReportBrowserImportResultAsync(CoreWebView2 core, BrowserImportResult result)
    {
        try
        {
            var payload = JsonSerializer.Serialize(new
            {
                success = result.Success,
                imported = result.Imported,
                browser = result.BrowserName,
                message = result.Message
            });
            await core.ExecuteScriptAsync(
                $"window.__ytubBrowserImportResult&&window.__ytubBrowserImportResult({payload})");
        }
        catch
        {
            // The page may already be navigating away.
        }
    }

    private async Task MeasureSpeedAsync()
    {
        if (_speedBusy)
        {
            return;
        }

        _speedBusy = true;
        await PushStateAsync();

        try
        {
            using var handler = new SocketsHttpHandler
            {
                UseProxy = false,
                ConnectTimeout = TimeSpan.FromSeconds(5),
                PooledConnectionLifetime = TimeSpan.Zero
            };

            // Measure through the same pinned IP the browser is using; system DNS
            // can hand back a blackholed address in the provider's rotation.
            var pin = _pins?.Pins.FirstOrDefault(p =>
                string.Equals(p.Host, "i.ytimg.com", StringComparison.OrdinalIgnoreCase));
            if (pin is not null && IPAddress.TryParse(pin.Ip, out var address))
            {
                handler.ConnectCallback = async (_, token) =>
                {
                    var socket = new Socket(address.AddressFamily, SocketType.Stream, ProtocolType.Tcp);
                    try
                    {
                        await socket.ConnectAsync(new IPEndPoint(address, 443), token);
                        return new NetworkStream(socket, ownsSocket: true);
                    }
                    catch
                    {
                        socket.Dispose();
                        throw;
                    }
                };
            }

            using var client = new HttpClient(handler)
            {
                Timeout = TimeSpan.FromSeconds(20)
            };
            using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(20));

            var best = 0d;
            for (var i = 0; i < 3; i++)
            {
                var url = $"https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg?ytub={Guid.NewGuid():N}";
                var sw = Stopwatch.StartNew();
                var bytes = await client.GetByteArrayAsync(url, cts.Token);
                sw.Stop();
                if (bytes.Length > 0 && sw.Elapsed.TotalSeconds > 0)
                {
                    best = Math.Max(best, bytes.Length * 8d / sw.Elapsed.TotalSeconds / 1_000_000d);
                }
            }

            _speedMbps = best > 0 ? Math.Round(best, 1) : null;
            _log.Info($"Speed test: {_speedMbps?.ToString("0.0") ?? "n/a"} Mbit/s");
            SetToast(_speedMbps is null ? "Не удалось измерить скорость." : $"Скорость: {_speedMbps:0.0} Мбит/с");
        }
        catch (Exception ex)
        {
            _log.Warn($"Speed test failed: {ex.GetType().Name}: {ex.Message}");
            _speedMbps = null;
            SetToast("Не удалось измерить скорость.");
        }
        finally
        {
            _speedBusy = false;
            await PushStateAsync();
        }
    }

    private void UpdateStatusUi()
    {
        var (kind, label, detail) = GetStatusParts();

        StatusText.Text = label;
        StatusDetailText.Text = detail;
        StatusDetailText.ToolTip = _winws.StatusDetail ?? detail;
        StatusDot.Fill = kind switch
        {
            "ready" => (Brush)FindResource("SuccessBrush"),
            "busy" => (Brush)FindResource("WarningBrush"),
            "error" or "conflict" => (Brush)FindResource("ErrorBrush"),
            _ => (Brush)FindResource("MutedBrush")
        };

        var busy = _probing || _winws.Status is WinwsStatus.Starting;
        StrategyCombo.IsEnabled = !busy;
        SettingsButton.IsEnabled = _browserInitialized && !busy;

        var showElevation = !_elevated && _needsElevation && !busy;
        ElevationButton.Visibility = showElevation ? Visibility.Visible : Visibility.Collapsed;

        var showRetry = !busy && _winws.Status is WinwsStatus.Paused;
        RetryBypassButton.Visibility = showRetry ? Visibility.Visible : Visibility.Collapsed;

        var showInstall = !busy && _serviceUnavailable && !_elevated;
        InstallServiceButton.Visibility = showInstall ? Visibility.Visible : Visibility.Collapsed;
        StatusActions.Visibility = showRetry || showInstall ? Visibility.Visible : Visibility.Collapsed;
        StatusDetailText.Visibility = showElevation ? Visibility.Collapsed : Visibility.Visible;

        if (_trayToggle is not null)
        {
            _trayToggle.Text = _winws.Status is WinwsStatus.On or WinwsStatus.Starting
                ? "Выключить обход"
                : "Включить обход";
        }

        SetStatusPulse(kind == "busy");
    }

    private (string Kind, string Label, string Detail) GetStatusParts()
    {
        if (_probing)
        {
            return ("busy", "Подбираю", "Проверяю обходы по очереди");
        }

        if (_browserFailed)
        {
            return ("error", "Нет связи", _browserDetail);
        }

        if (_needsElevation && _winws.Status is WinwsStatus.Off or WinwsStatus.Error)
        {
            return ("busy", "Нужны права", "Перезапустите YtUnblock с правами администратора");
        }

        if (_winws.Status is WinwsStatus.Paused)
        {
            return ("error", "Обход отключён", "Автоперезапуск остановлен после 5 сбоев. Попробуйте снова.");
        }

        if (_serviceUnavailable && _winws.Status is WinwsStatus.Off)
        {
            return ("off", "Обход недоступен", "Служба обхода не установлена или остановлена");
        }

        return _winws.Status switch
        {
            WinwsStatus.Starting => ("busy", "Подбираю", "Запускаю обход…"),
            WinwsStatus.On => ("ready", "Готово", $"Обход включён · PID {_winws.ProcessId}"),
            WinwsStatus.Conflict => ("conflict", "Нет связи", "Другой обходчик уже работает"),
            WinwsStatus.Error => ("error", "Нет связи", HumanWinwsDetail(_winws.StatusDetail)),
            _ => ("off", "Готово", string.IsNullOrWhiteSpace(_browserDetail) ? "Обход выключен" : _browserDetail)
        };
    }

    private static string HumanWinwsDetail(string? detail)
    {
        if (string.IsNullOrWhiteSpace(detail))
        {
            return "Обход не запустился — подробности в журнале";
        }

        if (detail.Contains("администратора", StringComparison.OrdinalIgnoreCase))
        {
            return "Нужны права администратора";
        }

        if (detail.Contains("чужой", StringComparison.OrdinalIgnoreCase)
            || detail.Contains("Обнаружен", StringComparison.OrdinalIgnoreCase))
        {
            return "Другой обходчик уже работает";
        }

        if (detail.Contains("не найден", StringComparison.OrdinalIgnoreCase))
        {
            return "Не найден файл обхода — проверьте папку winws";
        }

        if (detail.Contains("dry-run", StringComparison.OrdinalIgnoreCase))
        {
            return "Обход не прошёл проверку аргументов";
        }

        if (detail.Contains("завершился", StringComparison.OrdinalIgnoreCase)
            || detail.Contains("останов", StringComparison.OrdinalIgnoreCase))
        {
            return "Обход остановился — попробуйте снова";
        }

        return "Обход не запустился — подробности в журнале";
    }

    private void SetStatusPulse(bool active)
    {
        if (active && SystemParameters.ClientAreaAnimation)
        {
            _pulse ??= new DoubleAnimation(0.35, 1, TimeSpan.FromMilliseconds(900))
            {
                AutoReverse = true,
                RepeatBehavior = RepeatBehavior.Forever,
                EasingFunction = new SineEase { EasingMode = EasingMode.EaseInOut }
            };
            StatusDot.BeginAnimation(OpacityProperty, _pulse);
        }
        else
        {
            StatusDot.BeginAnimation(OpacityProperty, null);
            StatusDot.Opacity = 1;
        }
    }

    private async Task ToggleBypassAsync()
    {
        if (_probing)
        {
            return;
        }

        if (_winws.Status is WinwsStatus.On or WinwsStatus.Starting)
        {
            await _winws.StopAsync();
            _settings.ActiveBypassFingerprint = "";
            _settingsStore.Save(_settings);
            SetToast("Обход выключен");
            UpdateStatusUi();
            await PushStateAsync();
            return;
        }

        await StartBypassAsync(reloadPage: _browserInitialized);
    }

    private async Task StartBypassAsync(bool reloadPage, bool quiet = false)
    {
        if (_serviceUnavailable && !_elevated)
        {
            _log.Info("Bypass start skipped: the service is unavailable and the app is not elevated");
            SetToast("Обход недоступен. Установите службу.");
            UpdateStatusUi();
            await PushStateAsync();
            return;
        }

        _needsElevation = false;
        UpdateStatusUi();

        await _winws.StartAsync(_settings);
        var detail = _winws.StatusDetail;

        if (_winws.Status == WinwsStatus.On)
        {
            _needsElevation = false;
            _settings.ActiveBypassFingerprint = _winws.ActiveFingerprint;
            _settingsStore.Save(_settings);

            // BUG-13: the TLS probe that failed while the bypass was off is
            // repeated now that traffic can actually pass.
            if (!_pinsTlsVerified && _pins is not null && !_pinsRecheckPending)
            {
                _pinsRecheckPending = true;
                try
                {
                    _log.Info("Bypass is on; re-checking IP pins with TLS");
                    await ResolvePinsAsync();
                }
                finally
                {
                    _pinsRecheckPending = false;
                }
            }

            if (!quiet)
            {
                SetToast("Обход включён");
            }

            if (reloadPage && _browserInitialized)
            {
                Browser.CoreWebView2?.Reload();
            }
        }
        else if (_winws.Status == WinwsStatus.Paused)
        {
            _settings.ActiveBypassFingerprint = "";
            _settingsStore.Save(_settings);
            SetToast("Обход отключён после 5 сбоев.");
        }
        else if (detail?.Contains("администратора", StringComparison.OrdinalIgnoreCase) == true)
        {
            _needsElevation = true;
            ShowOverlay(
                OverlayMode.Elevation,
                "Нужны права администратора",
                "Обход использует драйвер WinDivert и запускается только с правами. Приложение перезапустится с тем же окном YouTube.",
                "Перезапустить с правами",
                "Позже",
                showTertiary: false);
        }
        else if (_winws.Status == WinwsStatus.Conflict)
        {
            SetToast("Другой обходчик уже работает. Остановите его вручную.");
        }
        else if (_winws.Status == WinwsStatus.Error)
        {
            SetToast(_serviceUnavailable
                ? "Обход недоступен. Установите службу."
                : "Обход не запустился. Подробности в журнале.");
        }

        UpdateStatusUi();
        await PushStateAsync();
    }

    private async void SettingsButton_Click(object sender, RoutedEventArgs e)
    {
        if (!_browserInitialized || Browser.CoreWebView2 is null)
        {
            SetToast("Настройки откроются, когда загрузится YouTube.");
            return;
        }

        if (_browserFailed)
        {
            ShowOverlay(
                OverlayMode.Connection,
                "Нет связи с YouTube",
                "Настройки живут на странице YouTube. Сначала восстановим соединение.",
                "Повторить",
                "Подобрать заново");
            return;
        }

        _pendingOpenSettings = true;
        if (!await TryOpenSettingsAsync(attempts: 5))
        {
            SetToast("Не удалось открыть настройки на странице.");
        }
    }

    private async Task<bool> TryOpenSettingsAsync(int attempts)
    {
        var core = Browser.CoreWebView2;
        if (core is null)
        {
            _pendingOpenSettings = true;
            return false;
        }

        for (var attempt = 0; attempt < attempts; attempt++)
        {
            try
            {
                var result = await core.ExecuteScriptAsync(
                    "(function(){if(!window.YtUnblock)return 'missing';window.YtUnblock.open();return 'ok';})()");
                if (result.Contains("ok", StringComparison.Ordinal))
                {
                    _pendingOpenSettings = false;
                    _log.Info("Settings sheet opened in page");
                    return true;
                }
            }
            catch (Exception ex)
            {
                _log.Warn($"Open settings attempt {attempt + 1} failed: {ex.Message}");
            }

            await Task.Delay(350);
        }

        _pendingOpenSettings = true;
        return false;
    }

    private async void AdminButton_Click(object sender, RoutedEventArgs e)
    {
        _needsElevation = true;
        ShowOverlay(
            OverlayMode.Elevation,
            "Нужны права администратора",
            "Обход использует драйвер WinDivert и запускается только с правами. Приложение перезапустится с тем же окном YouTube.",
            "Перезапустить с правами",
            "Позже",
            showTertiary: false);
        UpdateStatusUi();
        await PushStateAsync();
    }

    private void RelaunchElevated()
    {
        try
        {
            var exe = Environment.ProcessPath;
            if (string.IsNullOrWhiteSpace(exe))
            {
                _log.Error("Cannot relaunch: Environment.ProcessPath is empty");
                SetToast("Не удалось перезапустить приложение.");
                return;
            }

            _log.Info($"Relaunching elevated: {exe}");

            var psi = new ProcessStartInfo(exe)
            {
                UseShellExecute = true,
                Verb = "runas",
                WorkingDirectory = AppContext.BaseDirectory
            };

            Process.Start(psi);

            // Same clean shutdown as a normal exit: marks the close as an exit so
            // the tray does not cancel it, and releases yt-dlp/ffmpeg, media,
            // proxy and deferred state through OnClosing -> CleanupForExit.
            _exitRequested = true;
            Close();
        }
        catch (Win32Exception ex) when (ex.NativeErrorCode == 1223)
        {
            _log.Info("Elevated relaunch cancelled by the user");
            HideOverlay(showBrowser: !_browserFailed);
            SetToast("Перезапуск отменён");
        }
        catch (Exception ex)
        {
            _log.Error("Elevated relaunch failed", ex);
            SetToast("Не удалось перезапустить. Подробности в журнале.");
        }
    }

    private async void StrategyCombo_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_suppressStrategyChange || StrategyCombo.SelectedItem is not Strategy strategy)
        {
            return;
        }

        _settings.StrategyId = strategy.Id;
        _settings.StrategyArgs = strategy.Args;
        _settingsStore.Save(_settings);
        _monitorTried.Clear();
        _monitor?.ResetEpisode();

        _log.Info($"Strategy selected: {strategy.Id} ({strategy.Name}), verdict={strategy.Verdict}");
        _browserDetail = $"Стратегия: {strategy.Name}";

        if (strategy.IsKnownBad)
        {
            _log.Warn($"Strategy {strategy.Id} is marked NO_TRAFFIC - YouTube is expected to fail");
        }

        UpdateStatusUi();
        await PushStateAsync();

        if (_winws.Status is WinwsStatus.On or WinwsStatus.Starting)
        {
            _log.Info("Strategy changed while running - restarting winws");
            await _winws.StopAsync();
            await _winws.StartAsync(_settings);
            _settings.ActiveBypassFingerprint = _winws.ActiveFingerprint;
            _settingsStore.Save(_settings);
            UpdateStatusUi();
            await PushStateAsync();
        }
    }

    private async void OnStatusTick(object? sender, EventArgs e)
    {
        if (_probing)
        {
            return;
        }

        var wasAvailable = _winws.IsServiceAvailable;
        await _winws.RefreshStatusAsync();

        if (wasAvailable != _winws.IsServiceAvailable)
        {
            _serviceUnavailable = !_winws.IsServiceAvailable;
            UpdateStatusUi();
            await PushStateAsync();
        }
    }

    private async void RetryBypass_Click(object sender, RoutedEventArgs e)
    {        if (_serviceUnavailable)
        {
            var available = await _winws.InitializeAsync(_settings, TimeSpan.FromSeconds(10));
            _serviceUnavailable = !available;
            if (!available)
            {
                SetToast("Служба всё ещё недоступна. Установите её и повторите.");
                UpdateStatusUi();
                await PushStateAsync();
                return;
            }
        }

        _log.Info("Manual bypass retry requested");
        await StartBypassAsync(reloadPage: _browserInitialized);
    }

    private async void InstallService_Click(object sender, RoutedEventArgs e)
    {
        var installDir = AppContext.BaseDirectory.TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar);
        var setupScript = Path.Combine(installDir, "setup", "service-ca.ps1");
        try
        {
            if (File.Exists(setupScript))
            {
                await RunSetupScriptAsync(setupScript, installDir);
                return;
            }

            // Development tree: the MSI payload folder does not exist, use scripts\install-service.cmd.
            var devScript = FindDevServiceInstaller();
            if (devScript is null)
            {
                _log.Warn($"Service installer not found: {setupScript}");
                SetToast("Установите YtUnblock через установщик — установщик службы не найден.");
                return;
            }

            var repoRoot = Path.GetDirectoryName(Path.GetDirectoryName(devScript)) ?? installDir;
            _log.Info($"Launching dev service installer: {devScript} (UAC confirmation is expected)");
            try
            {
                Process.Start(new ProcessStartInfo
                {
                    FileName = "cmd.exe",
                    ArgumentList = { "/c", devScript },
                    WorkingDirectory = repoRoot,
                    UseShellExecute = true,
                    Verb = "runas",
                    WindowStyle = ProcessWindowStyle.Normal
                });
                SetToast("Подтвердите установку службы в окне Windows.");
            }
            catch (Win32Exception ex) when (ex.NativeErrorCode == 1223)
            {
                _log.Info("Service installation cancelled in the UAC prompt");
                SetToast("Установка службы отменена.");
            }
        }
        catch (Exception ex)
        {
            _log.Error("Could not start the service installer", ex);
            SetToast("Не удалось запустить установку службы.");
        }
    }

    private async Task RunSetupScriptAsync(string script, string installDir)
    {
        var logFile = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.CommonApplicationData),
            "YtUnblock",
            "logs",
            $"install-{DateTime.Now:yyyyMMdd}.log");

        string? userSid;
        try
        {
            using var identity = WindowsIdentity.GetCurrent();
            userSid = identity.User?.Value;
        }
        catch
        {
            userSid = null;
        }

        var startInfo = new ProcessStartInfo
        {
            FileName = "powershell.exe",
            WorkingDirectory = installDir,
            UseShellExecute = true,
            Verb = "runas",
            WindowStyle = ProcessWindowStyle.Hidden
        };
        foreach (var argument in new[]
                 {
                     "-NoLogo", "-NoProfile", "-ExecutionPolicy", "Bypass",
                     "-File", script,
                     "-Action", "Install",
                     "-InstallDir", installDir
                 })
        {
            startInfo.ArgumentList.Add(argument);
        }

        if (!string.IsNullOrWhiteSpace(userSid))
        {
            startInfo.ArgumentList.Add("-UserSid");
            startInfo.ArgumentList.Add(userSid);
        }

        _log.Info($"Launching service installer: {script} (UAC confirmation is expected)");
        SetToast("Подтвердите установку службы в окне Windows.");

        Process? process;
        try
        {
            process = Process.Start(startInfo);
        }
        catch (Win32Exception ex) when (ex.NativeErrorCode == 1223)
        {
            _log.Info("Service installation cancelled in the UAC prompt");
            SetToast("Установка службы отменена.");
            return;
        }

        if (process is null)
        {
            _log.Error("Service installer process did not start");
            SetToast("Не удалось запустить установку службы.");
            return;
        }

        using (process)
        {
            await process.WaitForExitAsync();
            var exitCode = process.ExitCode;
            _log.Info($"Service installer exited with code {exitCode}; log: {logFile}");

            if (exitCode != 0)
            {
                SetToast($"Не удалось установить службу (код {exitCode}). Лог: {logFile}");
                return;
            }

            var available = await _winws.InitializeAsync(_settings, TimeSpan.FromSeconds(15));
            _serviceUnavailable = !available;
            UpdateStatusUi();
            await PushStateAsync();

            SetToast(available
                ? "Служба установлена и готова."
                : $"Служба установлена, но пока не отвечает. Проверьте лог: {logFile}");
        }
    }

    private static string? FindDevServiceInstaller()
    {
        try
        {
            var directory = new DirectoryInfo(AppContext.BaseDirectory);
            for (var i = 0; i < 10 && directory is not null; i++)
            {
                var candidate = Path.Combine(directory.FullName, "scripts", "install-service.cmd");
                if (File.Exists(candidate))
                {
                    return candidate;
                }

                directory = directory.Parent;
            }
        }
        catch
        {
            // ignore inaccessible parents
        }

        return null;
    }

    private async Task BeginProbeAsync()
    {
        if (_probing)
        {
            return;
        }

        var proxyPort = EnsureMeasurementProxy();
        if (proxyPort is null)
        {
            SetToast("Автоподбору нужен локальный прокси. Проверьте режим сети в настройках.");
            return;
        }

        _probing = true;
        _probeSucceeded = false;
        _autotune.RestoreOnCancel = true;
        _probeCts = new CancellationTokenSource();
        _navRetryCts?.Cancel();
        _probeSteps.Clear();
        foreach (var strategy in _strategies)
        {
            _probeSteps.Add(new ProbeStepVm(strategy.Name));
        }

        ProbeProgress.Value = 0;
        ProbeProgress.Maximum = Math.Max(1, _strategies.Count);
        ProbeSubtitle.Text = "Проверяем обходы по очереди. Обычно это занимает до 8 минут.";
        ProbeHint.Visibility = Visibility.Collapsed;
        ProbeCancelButton.Visibility = Visibility.Visible;
        ProbeCancelButton.IsEnabled = true;
        ProbeCancelButton.Content = "Отмена";
        ProbeCloseButton.Content = "Закрыть";
        ProbeCloseButton.Visibility = Visibility.Collapsed;
        ProbeOverlay.Visibility = Visibility.Visible;
        ErrorOverlay.Visibility = Visibility.Collapsed;
        StartOverlay.Visibility = Visibility.Collapsed;
        Browser.Visibility = Visibility.Collapsed;
        UpdateStatusUi();
        await PushStateAsync();

        var progress = new Progress<AutotuneStepProgress>(OnProbeProgress);

        try
        {
            var outcome = await _autotune.RunAsync(
                _strategies,
                _settings,
                proxyPort.Value,
                _network,
                progress,
                _probeCts.Token);

            // "Обход работает" is only shown when the winner is really running.
            if (outcome.Found && outcome.Best is not null && _winws.Status == WinwsStatus.On)
            {
                _probeSucceeded = true;
                _settings.StrategyId = outcome.Best.Id;
                _settings.StrategyArgs = outcome.Best.Args;
                _settings.ActiveBypassFingerprint = _winws.ActiveFingerprint;
                _settingsStore.Save(_settings);

                _monitorTried.Clear();
                _monitor?.ResetEpisode();
                RefreshRankedCandidates();

                _suppressStrategyChange = true;
                StrategyCombo.SelectedItem = outcome.Best;
                _suppressStrategyChange = false;

                ProbeProgress.Value = ProbeProgress.Maximum;
                ProbeSubtitle.Text = "Готово, обход работает";
                ProbeHint.Text = $"{outcome.Best.Name} · {outcome.SpeedMBps:0.0} МБ/с. Профиль сохранён для этой сети.";
                ProbeHint.Visibility = Visibility.Visible;
                SetToast($"Обход работает · {outcome.SpeedMBps:0.0} МБ/с");

                FinishProbe();
                ProbeCloseButton.Content = "Готово";
                ProbeCloseButton.Focus();
            }
            else
            {
                MarkPendingStepsSkipped();
                ProbeSubtitle.Text = outcome.Found
                    ? "Победитель не запустился."
                    : outcome.Message;
                ProbeHint.Text = "Можно закрыть окно и попробовать снова.";
                ProbeHint.Visibility = Visibility.Visible;
                FinishProbe();
            }
        }
        catch (OperationCanceledException)
        {
            MarkPendingStepsSkipped();
            ProbeSubtitle.Text = "Подбор остановлен.";
            ProbeHint.Text = "Обход остался в рабочем состоянии.";
            ProbeHint.Visibility = Visibility.Visible;
            FinishProbe();
        }
        catch (Exception ex)
        {
            _log.Error("Autotune failed", ex);
            MarkPendingStepsSkipped();
            ProbeSubtitle.Text = "Подбор не удался.";
            ProbeHint.Text = "Обход остался в рабочем состоянии. Подробности в журнале.";
            ProbeHint.Visibility = Visibility.Visible;
            FinishProbe();
        }
        finally
        {
            _probing = false;
            _probeCts?.Dispose();
            _probeCts = null;
            UpdateStatusUi();
            await PushStateAsync();
        }
    }

    /// <summary>
    /// The browser may be in pin mode, but autotune always measures through the
    /// loopback proxy: that is the only path where the port-filter bypass applies.
    /// </summary>
    private int? EnsureMeasurementProxy()
    {
        _proxy ??= new LocalProxyServer(_log, _ipPin, _settings.BlockedIps, _settings);
        if (_proxy.IsRunning)
        {
            _proxyPort = _proxy.Port;
            return _proxy.Port;
        }

        try
        {
            _proxy.Start();
            _proxyPort = _proxy.Port;
            return _proxy.Port;
        }
        catch (Exception ex)
        {
            _log.Error("Measurement proxy could not start", ex);
            return null;
        }
    }

    private void OnProbeProgress(AutotuneStepProgress progress)
    {
        if (progress.Index < 0 || progress.Index >= _probeSteps.Count)
        {
            return;
        }

        _probeSteps[progress.Index].Apply(
            progress.State,
            progress.Detail,
            speedMBps: progress.SpeedMBps,
            successes: progress.Successes);
        ProbeProgress.Value = progress.State is ProbeStepState.Running
            ? progress.Index
            : progress.Index + 1;
    }

    private void MarkPendingStepsSkipped()
    {
        foreach (var step in _probeSteps)
        {
            if (step.StateText == "Ожидает")
            {
                step.Apply(ProbeStepState.Skipped);
            }
        }
    }

    private void FinishProbe()
    {
        ProbeCancelButton.Visibility = Visibility.Collapsed;
        ProbeCloseButton.Visibility = Visibility.Visible;
        ProbeCloseButton.Focus();
    }

    private async void ProbeCancel_Click(object sender, RoutedEventArgs e)
    {
        if (!_probing)
        {
            return;
        }

        ProbeCancelButton.IsEnabled = false;
        ProbeCancelButton.Content = "Отменяю…";
        _probeCts?.Cancel();
        await Task.CompletedTask;
    }

    private void ProbeClose_Click(object sender, RoutedEventArgs e)
    {
        CloseProbe(reload: _probeSucceeded);
    }

    private void CloseProbe(bool reload)
    {
        ProbeOverlay.Visibility = Visibility.Collapsed;

        if (_probeSucceeded)
        {
            _browserFailed = false;
            _navAttempt = 0;
        }

        if (_browserFailed)
        {
            ErrorOverlay.Visibility = Visibility.Visible;
            Browser.Visibility = Visibility.Collapsed;
        }
        else
        {
            ErrorOverlay.Visibility = Visibility.Collapsed;
            StartOverlay.Visibility = Visibility.Collapsed;
            Browser.Visibility = Visibility.Visible;
            if (reload && Browser.CoreWebView2 is not null)
            {
                Browser.CoreWebView2.Reload();
            }
        }

        UpdateStatusUi();
        _ = PushStateAsync();
    }

    private void ShowOverlay(
        OverlayMode mode,
        string title,
        string text,
        string primary,
        string secondary,
        bool showSecondary = true,
        bool showTertiary = true,
        bool showDetails = true)
    {
        _overlayMode = mode;
        OverlayTitle.Text = title;
        OverlayText.Text = text;
        OverlayPrimaryButton.Content = primary;
        OverlayPrimaryButton.IsEnabled = true;
        OverlaySecondaryButton.Content = secondary;
        OverlaySecondaryButton.Visibility = showSecondary ? Visibility.Visible : Visibility.Collapsed;
        OverlayTertiaryButton.Visibility = showTertiary ? Visibility.Visible : Visibility.Collapsed;
        OverlayDetailsButton.Visibility = showDetails && !string.IsNullOrWhiteSpace(_technicalDetail)
            ? Visibility.Visible
            : Visibility.Collapsed;
        OverlayDetailsPanel.Visibility = Visibility.Collapsed;
        OverlayDetailsText.Text = _technicalDetail;
        ErrorOverlay.Visibility = Visibility.Visible;
        StartOverlay.Visibility = Visibility.Collapsed;
        Browser.Visibility = Visibility.Collapsed;
        UpdateStatusUi();
        _ = PushStateAsync();
    }

    private void HideOverlay(bool showBrowser)
    {
        _overlayMode = OverlayMode.None;
        ErrorOverlay.Visibility = Visibility.Collapsed;
        OverlayDetailsPanel.Visibility = Visibility.Collapsed;
        if (showBrowser)
        {
            StartOverlay.Visibility = Visibility.Collapsed;
            Browser.Visibility = Visibility.Visible;
        }
        UpdateStatusUi();
    }

    private void OverlayDetails_Click(object sender, RoutedEventArgs e)
    {
        OverlayDetailsPanel.Visibility = OverlayDetailsPanel.Visibility == Visibility.Visible
            ? Visibility.Collapsed
            : Visibility.Visible;
    }

    private bool IsScreenshotMode() => !string.IsNullOrWhiteSpace(_screenshotPath);

    private async void OverlayPrimary_Click(object sender, RoutedEventArgs e)
    {
        switch (_overlayMode)
        {
            case OverlayMode.Connection:
                _browserFailed = false;
                OverlayPrimaryButton.IsEnabled = false;
                if (Browser.CoreWebView2 is null)
                {
                    HideOverlay(showBrowser: true);
                    await InitializeBrowserAsync();
                }
                else
                {
                    Browser.CoreWebView2.Navigate(_settings.StartUrl);
                }
                break;

            case OverlayMode.Elevation:
                RelaunchElevated();
                break;

            case OverlayMode.Browser:
                HideOverlay(showBrowser: true);
                _browserInitialized = false;
                await InitializeBrowserAsync();
                break;
        }
    }

    private async void OverlaySecondary_Click(object sender, RoutedEventArgs e)
    {
        switch (_overlayMode)
        {
            case OverlayMode.Connection:
                HideOverlay(showBrowser: false);
                await BeginProbeAsync();
                break;

            case OverlayMode.Elevation:
                HideOverlay(showBrowser: !_browserFailed);
                break;

            case OverlayMode.Browser:
                OpenLogs();
                break;
        }
    }

    private void OverlayTertiary_Click(object sender, RoutedEventArgs e)
    {
        OpenLogs();
    }

    private void OpenLogs()
    {
        try
        {
            Process.Start(new ProcessStartInfo
            {
                FileName = "explorer.exe",
                Arguments = $"\"{_log.LogDirectory}\"",
                UseShellExecute = true
            });
        }
        catch (Exception ex)
        {
            _log.Warn($"Could not open the log folder: {ex.Message}");
        }
    }

    private void SetToast(string text)
    {
        // Only updates state; the coalesced push below delivers it together with
        // any other change instead of issuing a separate ExecuteScriptAsync.
        _toast = new ToastMessage(text, DateTime.UtcNow);
        RequestStatePush();
    }

    /// <summary>
    /// Requests a coalesced state push (200–300 ms debounce). Bursts of download
    /// ticks, toasts and monitor snapshots collapse into one BuildState call.
    /// </summary>
    private void RequestStatePush(bool immediate = false)
    {
        if (Dispatcher.CheckAccess())
        {
            RequestStatePushCore(immediate);
        }
        else
        {
            Dispatcher.BeginInvoke(new Action(() =>
            {
                if (!_exitRequested)
                {
                    RequestStatePushCore(immediate);
                }
            }));
        }
    }

    private void RequestStatePushCore(bool immediate)
    {
        if (_exitRequested)
        {
            return;
        }

        _pushDirty = true;
        _pushTimer.Stop();
        _pushTimer.Interval = TimeSpan.FromMilliseconds(immediate ? 1 : 220);
        _pushTimer.Start();
    }

    private void OnPushTimerTick(object? sender, EventArgs e)
    {
        _pushTimer.Stop();
        _ = FlushStatePushAsync();
    }

    /// <summary>
    /// Single ordered pump for WebView state messages: only one ExecuteScriptAsync
    /// is in flight, and changes that arrive meanwhile are sent in the next pass.
    /// </summary>
    private async Task FlushStatePushAsync()
    {
        if (_pushLoopRunning)
        {
            return;
        }

        _pushLoopRunning = true;
        try
        {
            while (_pushDirty)
            {
                var core = Browser.CoreWebView2;
                if (core is null)
                {
                    _pushDirty = false;
                    break;
                }

                _pushDirty = false;
                try
                {
                    var json = JsonSerializer.Serialize(BuildState());
                    await core.ExecuteScriptAsync(
                        $"window.YtUnblock&&window.YtUnblock.applyState({json});");
                }
                catch (Exception ex)
                {
                    _log.Warn($"State push failed: {ex.Message}");
                }
            }
        }
        finally
        {
            _pushLoopRunning = false;
            if (_pushDirty && !_exitRequested)
            {
                RequestStatePushCore(false);
            }
        }
    }

    private Task PushStateAsync()
    {
        RequestStatePush();
        return Task.CompletedTask;
    }

    private object BuildState()
    {
        var (kind, label, detail) = GetStatusParts();
        var selected = _strategies.FirstOrDefault(
                           s => string.Equals(s.Id, _settings.StrategyId, StringComparison.OrdinalIgnoreCase))
                       ?? _strategies.FirstOrDefault();

        var pins = new List<object>();
        var bypassOn = _winws.Status is WinwsStatus.On or WinwsStatus.Starting;
        var tlsVerified = _pinsTlsVerified && bypassOn;
        var tlsNote = tlsVerified
            ? ""
            : bypassOn
                ? "TLS-проба не прошла: выбран адрес, доступный только по TCP. Проверка повторится после перезапуска обхода."
                : "Обход выключен — TLS не проверен. Проверка повторится после запуска обхода.";
        if (_pins is not null)
        {
            foreach (var pin in _pins.Pins)
            {
                pins.Add(new
                {
                    host = pin.Host,
                    ip = pin.Ip,
                    source = pin.Source,
                    tcpConnectMs = pin.TcpConnectMs,
                    alive = true,
                    tlsVerified,
                    tlsNote
                });
            }
        }

        var strategies = _strategies.Select(s => new
        {
            id = s.Id,
            name = s.Name,
            verdict = s.Verdict
        }).ToList();

        return new
        {
            app = new
            {
                version = UpdateService.CurrentVersionText,
                webview2 = Browser.CoreWebView2?.Environment.BrowserVersionString ?? "—",
                dotnet = Environment.Version.ToString(),
                settingsPath = _settingsStore.SettingsPath
            },
            updateFeedUrl = UpdateService.EffectiveFeedUrl(_settings),
            status = new { kind, label, detail },
            strategy = new { id = selected?.Id ?? _settings.StrategyId, name = selected?.Name ?? "" },
            strategies,
            settings = new
            {
                dohEnabled = _settings.DohEnabled,
                launchWithWindows = _settings.LaunchWithWindows,
                minimizeToTray = _settings.MinimizeToTray,
                autoStartBypass = _settings.AutoStartBypass,
                autoDownloadDeferred = _settings.AutoDownloadDeferred,
                autoDownloadQuality = NormalizeQuality(_settings.AutoDownloadQuality),
                autoDownloadMaxMB = ClampMaxMb(_settings.AutoDownloadMaxMB),
                deleteWatchedDownloads = _settings.DeleteWatchedDownloads,
                offerBrowserSignIn = _settings.OfferBrowserSignIn,
                bypassEnabled = _winws.Status is WinwsStatus.On or WinwsStatus.Starting,
                serviceAvailable = _winws.IsServiceAvailable
            },
            network = new
            {
                dohUsed = _pins?.UsedDoh ?? false,
                resolverRules = _pins?.HostResolverRules ?? "",
                tlsVerified,
                tlsNote,
                pins
            },
            ffmpeg = new
            {
                found = _ffmpegPath is not null,
                path = _ffmpegPath ?? "",
                note = _ffmpegPath is null
                    ? "1080p требует склейки: скачивание в 1080p недоступно без ffmpeg."
                    : "Склейка видео и звука работает."
            },
            speedMbps = _speedMbps ?? 0,
            speedBusy = _speedBusy,
            deferred = BuildDeferredState(),
            downloads = BuildDownloadsState(),
            monitor = new
            {
                state = _monitorSnapshot.State.ToString().ToLowerInvariant(),
                label = _monitorSnapshot.Label,
                detail = _monitorSnapshot.Detail,
                failures = _monitorSnapshot.Failures
            },
            toast = _toast is null ? null : new { text = _toast.Text, at = _toast.At.ToString("O") }
        };
    }

    private object BuildDeferredState()
    {
        var items = _deferred.Snapshot();
        var downloads = _downloads.Snapshot();
        return new
        {
            count = items.Count,
            items = items.Select(item => new
            {
                videoId = item.VideoId,
                title = item.Title,
                channel = item.Channel,
                thumbnailUrl = item.ThumbnailUrl,
                durationSec = item.DurationSec,
                addedAt = item.AddedAt.ToString("O"),
                lastPositionSec = item.LastPositionSec,
                watchedSec = item.WatchedSec,
                download = BuildDeferredDownloadState(item.VideoId, downloads)
            }).ToList(),
            @event = _deferredEvent is null ? null : new
            {
                kind = _deferredEvent.Kind,
                at = _deferredEvent.At.ToString("O"),
                filesDeleted = _deferredEvent.FilesDeleted,
                filesKept = _deferredEvent.FilesKept,
                video = _deferredEvent.Video
            }
        };
    }

    /// <summary>One-line download state shown under a deferred card.</summary>
    private static object? BuildDeferredDownloadState(string videoId, IReadOnlyList<DownloadItem> downloads)
    {
        var list = downloads
            .Where(item => string.Equals(item.VideoId, videoId, StringComparison.Ordinal))
            .ToList();
        if (list.Count == 0)
        {
            return null;
        }

        var ready = list
            .Where(item => item.Status == DownloadItem.StatusReady)
            .OrderByDescending(item => item.Quality)
            .FirstOrDefault();
        if (ready is not null)
        {
            return new
            {
                status = "ready",
                quality = ready.Quality,
                sizeLabel = DownloadService.FormatBytes(ready.Bytes),
                retryable = false
            };
        }

        var active = list.FirstOrDefault(item => item.Status == DownloadItem.StatusDownloading);
        if (active is not null)
        {
            return new
            {
                status = "downloading",
                quality = active.Quality,
                percent = Math.Round(active.Percent, 0),
                speed = active.Speed,
                eta = active.Eta,
                phase = active.Phase,
                retryable = false
            };
        }

        var queued = list.FirstOrDefault(item => item.Status == DownloadItem.StatusQueued);
        if (queued is not null)
        {
            return new
            {
                status = "queued",
                quality = queued.Quality,
                percent = 0.0,
                speed = "",
                retryable = false
            };
        }

        var tooLarge = list.FirstOrDefault(item => item.Status == DownloadItem.StatusSkippedTooLarge);
        if (tooLarge is not null)
        {
            return new
            {
                status = "too_large",
                quality = tooLarge.Quality,
                retryable = true
            };
        }

        var error = list.FirstOrDefault(item => item.Status == DownloadItem.StatusError);
        if (error is not null)
        {
            return new
            {
                status = "error",
                quality = error.Quality,
                error = error.Error,
                retryable = true
            };
        }

        return null;
    }

    private object BuildDownloadsState()
    {
        var items = _downloads.Snapshot();
        var ready = items.Where(item => item.Status == DownloadItem.StatusReady).ToList();
        return new
        {
            count = ready.Count,
            activeCount = items.Count(item => item.IsActive),
            totalBytes = ready.Sum(item => item.Bytes),
            folder = _downloads.Folder,
            items = items.Select(item => new
            {
                id = item.Id,
                videoId = item.VideoId,
                title = item.Title,
                channel = item.Channel,
                quality = item.Quality,
                filePath = item.FilePath,
                bytes = item.Bytes,
                sizeLabel = DownloadService.FormatBytes(item.Bytes),
                createdAt = item.CreatedAt.ToString("O"),
                status = item.Status,
                percent = Math.Round(item.Percent, 1),
                speed = item.Speed,
                eta = item.Eta,
                phase = item.Phase,
                error = item.Error
            }).ToList()
        };
    }

    private void ApplyTraySetting()
    {
        if (_settings.MinimizeToTray)
        {
            if (_tray is not null)
            {
                return;
            }

            try
            {
                var menu = new WinForms.ContextMenuStrip();
                menu.Items.Add("Открыть", null, (_, _) => Dispatcher.Invoke(() => _ = RestoreFromTrayAsync()));

                _trayToggle = new WinForms.ToolStripMenuItem("Выключить обход");
                _trayToggle.Click += (_, _) => Dispatcher.Invoke(() => _ = ToggleBypassAsync());
                menu.Items.Add(_trayToggle);
                menu.Items.Add("Проверить обновления", null, (_, _) => Dispatcher.Invoke(() => _ = CheckForUpdatesAsync()));
                menu.Items.Add(new WinForms.ToolStripSeparator());
                menu.Items.Add("Выход", null, (_, _) => Dispatcher.Invoke(ExitFromTray));

                _tray = new WinForms.NotifyIcon
                {
                    Icon = System.Drawing.SystemIcons.Application,
                    Text = "YtUnblock",
                    Visible = true,
                    ContextMenuStrip = menu
                };
                _tray.DoubleClick += (_, _) => Dispatcher.Invoke(() => _ = RestoreFromTrayAsync());
                _tray.BalloonTipTitle = "YtUnblock";
                _tray.BalloonTipText = "Обход работает в фоне.";
                _log.Info("Tray icon created");
            }
            catch (Exception ex)
            {
                _log.Warn($"Tray icon is unavailable: {ex.Message}");
            }
        }
        else if (_tray is not null)
        {
            _tray.Visible = false;
            _tray.Dispose();
            _tray = null;
            _trayToggle = null;
            _log.Info("Tray icon removed");
        }
    }

    /// <summary>
    /// F11 must work while the YouTube page has keyboard focus. WebView2 handles
    /// F11 as a browser accelerator before the page sees it, so intercept it on
    /// the controller and stop it there. The controller is only exposed through
    /// the WPF wrapper's private property in this package version, hence the
    /// reflection; a failure is not fatal, F11 keeps working from the app panel.
    /// </summary>
    private void AttachFullScreenAccelerator()
    {
        try
        {
            var controller = FindCoreWebView2Controller();
            if (controller is null)
            {
                _log.Warn("F11 accelerator hook: controller is not available");
                return;
            }

            controller.AcceleratorKeyPressed += OnBrowserAcceleratorKeyPressed;
            _log.Info("F11 accelerator hook: attached");
        }
        catch (Exception ex)
        {
            _log.Warn($"F11 accelerator hook is unavailable: {ex.GetType().Name}: {ex.Message}");
        }
    }

    /// <summary>
    /// The WPF control keeps its controller in a private WebView2Base helper
    /// (see m_webview2Base), and that helper exposes CoreWebView2Controller only
    /// internally. Reflection is the only way to reach the controller in this
    /// package version; the key handling is skipped gracefully if it moves.
    /// </summary>
    private CoreWebView2Controller? FindCoreWebView2Controller()
    {
        var holderField = typeof(Microsoft.Web.WebView2.Wpf.WebView2).GetField(
            "m_webview2Base",
            BindingFlags.Instance | BindingFlags.NonPublic);
        var holder = holderField?.GetValue(Browser);
        if (holder is null)
        {
            return null;
        }

        for (var type = holder.GetType(); type is not null; type = type.BaseType)
        {
            var property = type.GetProperty(
                "CoreWebView2Controller",
                BindingFlags.Instance | BindingFlags.NonPublic | BindingFlags.Public | BindingFlags.DeclaredOnly);
            if (property?.GetValue(holder) is CoreWebView2Controller controller)
            {
                return controller;
            }
        }

        return null;
    }

    private void OnBrowserAcceleratorKeyPressed(object? sender, CoreWebView2AcceleratorKeyPressedEventArgs e)
    {
        if (e.VirtualKey != 0x7A /* VK_F11 */
            || e.KeyEventKind is not (CoreWebView2KeyEventKind.KeyDown or CoreWebView2KeyEventKind.SystemKeyDown))
        {
            return;
        }

        e.Handled = true;

        if (Dispatcher.CheckAccess())
        {
            ToggleAppFullScreen("browser");
        }
        else
        {
            _ = Dispatcher.InvokeAsync(() => ToggleAppFullScreen("browser"));
        }
    }

    /// <summary>
    /// WebView2 raises this when the page enters or leaves HTML full screen
    /// (YouTube's player button or the player's own Esc handling). The page
    /// cannot resize the host window, so the window chrome has to follow.
    /// </summary>
    private void OnContainsFullScreenElementChanged(object? sender, object e)
    {
        var core = Browser.CoreWebView2;
        if (core is null)
        {
            return;
        }

        var active = core.ContainsFullScreenElement;
        _log.Info($"Page full-screen element: {(active ? "entered" : "left")}");

        if (Dispatcher.CheckAccess())
        {
            SetVideoFullScreen(active);
        }
        else
        {
            _ = Dispatcher.InvokeAsync(() => SetVideoFullScreen(active));
        }
    }

    private void SetVideoFullScreen(bool active)
    {
        if (_videoFullScreen == active)
        {
            return;
        }

        _videoFullScreen = active;
        UpdateFullScreenLayout();
    }

    private void ToggleAppFullScreen(string source)
    {
        var now = DateTime.UtcNow;
        if ((now - _lastFullScreenToggleAt).TotalMilliseconds < 250)
        {
            _log.Info($"F11 toggle ignored as a duplicate ({source})");
            return;
        }

        _lastFullScreenToggleAt = now;
        _appFullScreen = !_appFullScreen;
        _log.Info($"App full-screen: {(_appFullScreen ? "on" : "off")} ({source})");
        UpdateFullScreenLayout();
    }

    /// <summary>
    /// Video full screen and the F11 app full screen share one window layout:
    /// it stays active while either reason is active.
    /// </summary>
    private void UpdateFullScreenLayout()
    {
        var active = _videoFullScreen || _appFullScreen;
        if (active == _fullScreenLayoutApplied)
        {
            return;
        }

        _fullScreenLayoutApplied = active;
        if (active)
        {
            EnterFullScreenLayout();
        }
        else
        {
            ExitFullScreenLayout(restoreWindowState: true);
        }
    }

    private void EnterFullScreenLayout()
    {
        _log.Info($"Entering full-screen layout (video={_videoFullScreen}, app={_appFullScreen})");

        _savedWindowState = WindowState;
        _savedWindowStyle = WindowStyle;
        _savedResizeMode = ResizeMode;
        _savedTitle = Title;
        _savedTopBarHeight = TopBarRow.Height;
        _savedTopBarVisibility = TopBar.Visibility;

        var bounds = WindowState == WindowState.Normal
            ? new Rect(Left, Top, ActualWidth, ActualHeight)
            : RestoreBounds;
        _savedBounds = bounds;
        _hasSavedBounds = !bounds.IsEmpty && bounds.Width > 0 && bounds.Height > 0;

        // The 48 px top panel would otherwise eat the first rows of the video.
        TopBar.Visibility = Visibility.Collapsed;
        TopBarRow.Height = new GridLength(0);

        // Classic WPF full-screen dance: leave Maximized while the frame still
        // exists, drop the chrome, then maximize again so the client area also
        // covers the taskbar.
        WindowState = WindowState.Normal;
        WindowStyle = WindowStyle.None;
        ResizeMode = ResizeMode.NoResize;
        WindowState = WindowState.Maximized;
        Title = string.Empty;
    }

    private void ExitFullScreenLayout(bool restoreWindowState)
    {
        _log.Info("Leaving full-screen layout");

        if (restoreWindowState)
        {
            // Leave Maximized before putting the frame back, otherwise WPF keeps
            // the full-monitor client size for the restored window.
            WindowState = WindowState.Normal;
        }

        WindowStyle = _savedWindowStyle;
        ResizeMode = _savedResizeMode;
        Title = _savedTitle;
        TopBar.Visibility = _savedTopBarVisibility;
        TopBarRow.Height = _savedTopBarHeight;

        if (!restoreWindowState)
        {
            return;
        }

        if (_savedWindowState == WindowState.Normal && _hasSavedBounds)
        {
            Left = _savedBounds.Left;
            Top = _savedBounds.Top;
            Width = _savedBounds.Width;
            Height = _savedBounds.Height;
        }

        WindowState = _savedWindowState == WindowState.Minimized
            ? WindowState.Normal
            : _savedWindowState;
        _hasSavedBounds = false;
    }

    /// <summary>Drops full screen without touching WindowState (hide to tray, minimize).</summary>
    private void ForceLeaveFullScreen(bool restoreWindowState)
    {
        _videoFullScreen = false;
        _appFullScreen = false;

        if (!_fullScreenLayoutApplied)
        {
            return;
        }

        _log.Info("Full-screen layout dropped for a window state change");
        _fullScreenLayoutApplied = false;
        ExitFullScreenLayout(restoreWindowState);
    }

    private void OnWindowPreviewKeyDown(object? sender, System.Windows.Input.KeyEventArgs e)
    {
        if (e.Key == Key.F11)
        {
            e.Handled = true;
            ToggleAppFullScreen("wpf");
            return;
        }

        if (e.Key == Key.Escape && _fullScreenLayoutApplied && !_videoFullScreen)
        {
            e.Handled = true;
            _appFullScreen = false;
            UpdateFullScreenLayout();
        }
    }

    private void OnWindowStateChanged(object? sender, EventArgs e)
    {
        if (WindowState == WindowState.Minimized)
        {
            // Restoring from the taskbar or tray must bring back a normal window,
            // not a borderless maximized one.
            ForceLeaveFullScreen(restoreWindowState: false);

            if (_settings.MinimizeToTray)
            {
                Hide();
            }
        }
    }

    private async Task RestoreFromTrayAsync()
    {
        Show();
        ShowInTaskbar = true;
        WindowState = WindowState.Normal;
        Activate();

        if (!_browserInitialized)
        {
            var pinMode = IsPinMode();
            if (pinMode)
            {
                await ResolvePinsAsync();
            }

            await InitializeBrowserAsync();
            if (!pinMode && _pins is null)
            {
                _ = ResolvePinsAsync();
            }
        }
    }

    private void ExitFromTray()
    {
        _exitRequested = true;
        Close();
    }

    private async Task CaptureAndExitAsync(string path)
    {
        try
        {
            var deadline = DateTime.UtcNow.AddSeconds(35);
            while (!_navigationCompleted && DateTime.UtcNow < deadline)
            {
                await Task.Delay(250);
            }

            if (string.Equals(_screenshotView, "settings", StringComparison.OrdinalIgnoreCase))
            {
                await TryOpenSettingsAsync(attempts: 12);
                await Task.Delay(2200);
            }
            else if (string.Equals(_screenshotView, "pins", StringComparison.OrdinalIgnoreCase))
            {
                await TryOpenSettingsAsync(attempts: 12);
                await Task.Delay(1200);
                var scrolled = await Browser.CoreWebView2!.ExecuteScriptAsync(
                    "(function(){var r=document.getElementById('ytub-root');" +
                    "var e=r&&r.shadowRoot&&r.shadowRoot.getElementById('ytub-pins');" +
                    "if(!e)return 'missing';e.scrollIntoView({block:'center'});return e.textContent;})()");
                _log.Info($"QA pins scroll: {scrolled}");
                await Task.Delay(1000);
            }
            else if (string.Equals(_screenshotView, "ffmpeg", StringComparison.OrdinalIgnoreCase))
            {
                await TryOpenSettingsAsync(attempts: 12);
                await Task.Delay(1200);
                var scrolled = await Browser.CoreWebView2!.ExecuteScriptAsync(
                    "(function(){var r=document.getElementById('ytub-root');" +
                    "var e=r&&r.shadowRoot&&r.shadowRoot.getElementById('ytub-ffmpeg');" +
                    "if(!e)return 'missing';e.scrollIntoView({block:'center'});return e.textContent;})()");
                _log.Info($"QA ffmpeg scroll: {scrolled}");
                await Task.Delay(1000);
            }
            else if (string.Equals(_screenshotView, "error", StringComparison.OrdinalIgnoreCase))
            {
                _browserFailed = true;
                _browserDetail = "Соединение с YouTube прервалось. Возможно, IP перестал отвечать.";
                ShowOverlay(
                    OverlayMode.Connection,
                    "Нет связи с YouTube",
                    "Соединение с YouTube прервалось. Возможно, IP перестал отвечать.",
                    "Повторить",
                    "Подобрать заново");
                await Task.Delay(500);
            }
            else if (string.Equals(_screenshotView, "fallback", StringComparison.OrdinalIgnoreCase))
            {
                // Let the 5 s menu timer and the fallback gear settle.
                await Task.Delay(6000);
            }
            else if (string.Equals(_screenshotView, "gear", StringComparison.OrdinalIgnoreCase))
            {
                await Task.Delay(6000);
                await Browser.CoreWebView2!.ExecuteScriptAsync(
                    "window.YtUnblock&&window.YtUnblock._debug.fallback()&&window.YtUnblock._debug.fallback().click()");
                await Task.Delay(1200);
            }
            else if (string.Equals(_screenshotView, "menu", StringComparison.OrdinalIgnoreCase))
            {
                // QA only: Google sign-in is required for the real /account sidebar,
                // so host the real selector shape and let the injected menu item land in it.
                await Browser.CoreWebView2!.ExecuteScriptAsync(
                    "(function(){if(document.querySelector('ytd-settings-sidebar-renderer'))return 'exists';" +
                    "var sidebar=document.createElement('ytd-settings-sidebar-renderer');" +
                    "sidebar.style.cssText='position:fixed;left:0;top:80px;bottom:0;width:300px;background:#0f0f0f;z-index:9999;display:block;padding-top:12px';" +
                    "var items=document.createElement('div');items.id='items';sidebar.appendChild(items);" +
                    "document.body.appendChild(sidebar);return 'made';})()");
                await Task.Delay(900);
                var clicked = await Browser.CoreWebView2!.ExecuteScriptAsync(
                    "(function(){var item=document.getElementById('ytub-menu-item');if(!item)return 'missing';item.click();return 'clicked';})()");
                _log.Info($"Synthetic settings menu click: {clicked}");
                await Task.Delay(1200);
            }
            else if (string.Equals(_screenshotView, "rights", StringComparison.OrdinalIgnoreCase))
            {
                _needsElevation = true;
                _browserFailed = false;
                UpdateStatusUi();
                await Task.Delay(500);
            }
            else if (string.Equals(_screenshotView, "probe", StringComparison.OrdinalIgnoreCase))
            {
                await BeginProbeAsync();
                await Task.Delay(1200);
            }
            else if (string.Equals(_screenshotView, "import", StringComparison.OrdinalIgnoreCase))
            {
                var core = Browser.CoreWebView2!;
                await TryOpenSettingsAsync(attempts: 12);
                await Task.Delay(900);
                var clicked = await core.ExecuteScriptAsync(
                    "(function(){var root=document.getElementById('ytub-root');" +
                    "var button=root&&root.shadowRoot&&" +
                    "(root.shadowRoot.getElementById('ytub-browser-import')||root.shadowRoot.getElementById('ytub-firefox'));" +
                    "if(!button)return 'missing';button.click();return 'clicked';})()");
                _log.Info($"Browser import click: {clicked}");
                await Task.Delay(6000);

                var cookieCount = await core.ExecuteScriptAsync(
                    "(function(){var parts=String(document.cookie||'').split(';').map(function(s){return s.trim();})" +
                    ".filter(Boolean);return String(parts.length);})()");
                _log.Info($"Visible non-HttpOnly cookie count on YouTube after import: {cookieCount}");
                await core.ExecuteScriptAsync(
                    "document.cookie='ytub_test=; Max-Age=0; path=/; domain=.youtube.com'");
            }
            else if (string.Equals(_screenshotView, "google", StringComparison.OrdinalIgnoreCase))
            {
                var core = Browser.CoreWebView2!;
                _navigationCompleted = false;
                core.Navigate("https://accounts.google.com/ServiceLogin?hl=ru");

                var googleDeadline = DateTime.UtcNow.AddSeconds(30);
                while (!_navigationCompleted && DateTime.UtcNow < googleDeadline)
                {
                    await Task.Delay(250);
                }

                await Task.Delay(2500);
                var ua = await core.ExecuteScriptAsync("navigator.userAgent");
                _log.Info($"Google sign-in UA: {ua}");

                var textJson = await core.ExecuteScriptAsync(
                    "document.body?document.body.innerText.slice(0,3000):''");
                var text = textJson;
                try
                {
                    text = JsonSerializer.Deserialize<string>(textJson) ?? textJson;
                }
                catch
                {
                    // keep the raw JSON if it is not a JSON string
                }

                _log.Info($"Google sign-in page text: {text.Replace("\r", " ").Replace("\n", " | ")}");

                var blocked = text.Contains("browser or app may not be secure", StringComparison.OrdinalIgnoreCase)
                              || text.Contains("небезопасн", StringComparison.OrdinalIgnoreCase)
                              || text.Contains("couldn't sign you in", StringComparison.OrdinalIgnoreCase)
                              || text.Contains("Не удалось войти", StringComparison.OrdinalIgnoreCase);
                _log.Info($"Google sign-in block detected: {blocked}");
            }
            else if (string.Equals(_screenshotView, "video", StringComparison.OrdinalIgnoreCase))
            {
                // Media verification: navigate to a 10 s public video and let the
                // proxy log show googlevideo traffic on ports 40000-40099.
                await Browser.CoreWebView2!.ExecuteScriptAsync(
                    "location.href='https://www.youtube.com/watch?v=aqz-KE-bpKQ'");
                await Task.Delay(20000);
            }
            else if (string.Equals(_screenshotView, "speed", StringComparison.OrdinalIgnoreCase))
            {
                await TryOpenSettingsAsync(attempts: 12);
                await Task.Delay(900);
                var clicked = await Browser.CoreWebView2!.ExecuteScriptAsync(
                    "(function(){var root=document.getElementById('ytub-root');var button=root&&root.shadowRoot&&root.shadowRoot.getElementById('ytub-speed-btn');if(!button)return 'missing';button.click();return 'clicked';})()");
                _log.Info($"In-page speed click: {clicked}");
                await Task.Delay(6000);
            }
            else if (string.Equals(_screenshotView, "toggle", StringComparison.OrdinalIgnoreCase))
            {
                await TryOpenSettingsAsync(attempts: 12);
                await Task.Delay(1200);
                var clicked = await Browser.CoreWebView2!.ExecuteScriptAsync(
                    "(function(){var root=document.getElementById('ytub-root');var button=root&&root.shadowRoot&&root.shadowRoot.getElementById('ytub-doh');if(!button)return 'missing';button.click();return 'clicked';})()");
                _log.Info($"In-page DoH toggle click: {clicked}");
                await Task.Delay(1500);
            }
            else if (string.Equals(_screenshotView, "deferred-finish", StringComparison.OrdinalIgnoreCase))
            {
                // QA of the 90% rule without waiting 10 minutes for the real clip:
                // add an entry, show the list, then feed one progress sample at 95%.
                await Task.Delay(6000);

                var qaItem = new DeferredVideo
                {
                    VideoId = "aqz-KE-bpKQ",
                    Title = "Big Buck Bunny 60fps 4K - Official Blender Foundation Short Film",
                    Channel = "Blender",
                    ThumbnailUrl = "https://i.ytimg.com/vi/aqz-KE-bpKQ/mqdefault.jpg",
                    DurationSec = 634.6,
                    LastPositionSec = 12,
                    WatchedSec = 12
                };
                _deferred.Add(qaItem);
                await PushStateAsync();

                await Browser.CoreWebView2!.ExecuteScriptAsync(
                    "window.YtUnblock&&window.YtUnblock._debug.openDeferred()");
                await Task.Delay(900);

                var autoRemoved = _deferred.RecordProgress(
                    qaItem.VideoId,
                    qaItem.DurationSec * 0.95,
                    qaItem.DurationSec * 0.95,
                    qaItem.DurationSec,
                    out var removedItem);
                if (autoRemoved && removedItem is not null)
                {
                    _deferredEvent = new DeferredEvent("watched", removedItem, DateTime.UtcNow, false);
                }

                _log.Info($"Deferred finish QA: removed={autoRemoved}");
                await PushStateAsync();
                await Task.Delay(1600);
            }
            else if (string.Equals(_screenshotView, "defer", StringComparison.OrdinalIgnoreCase)
                     || string.Equals(_screenshotView, "deferred", StringComparison.OrdinalIgnoreCase)
                     || string.Equals(_screenshotView, "deferred-empty", StringComparison.OrdinalIgnoreCase))
            {
                var core = Browser.CoreWebView2!;
                if (string.Equals(_screenshotView, "defer", StringComparison.OrdinalIgnoreCase))
                {
                    await core.ExecuteScriptAsync(
                        "location.href='https://www.youtube.com/watch?v=aqz-KE-bpKQ'");
                    await Task.Delay(18000);

                    var clicked = await core.ExecuteScriptAsync(
                        "window.YtUnblock&&window.YtUnblock._debug.ensureDeferred?window.YtUnblock._debug.ensureDeferred():'missing'");
                    _log.Info($"Deferred action: {clicked}");
                    await Task.Delay(1800);
                }
                else if (string.Equals(_screenshotView, "deferred", StringComparison.OrdinalIgnoreCase))
                {
                    await Task.Delay(5000);
                    await core.ExecuteScriptAsync(
                        "window.YtUnblock&&window.YtUnblock._debug.openDeferred()");
                    await Task.Delay(1500);
                }
                else
                {
                    await Task.Delay(5000);
                    await core.ExecuteScriptAsync(
                        "window.YtUnblock&&window.YtUnblock._debug.openDeferredEmpty()");
                    await Task.Delay(900);
                }
            }
            else if (string.Equals(_screenshotView, "autotune", StringComparison.OrdinalIgnoreCase))
            {
                await RunAutotuneQaAsync();
            }
            else if (string.Equals(_screenshotView, "spa", StringComparison.OrdinalIgnoreCase))
            {
                await RunSpaQaAsync();
            }
            else if (string.Equals(_screenshotView, "download", StringComparison.OrdinalIgnoreCase)
                     || string.Equals(_screenshotView, "downloads-menu", StringComparison.OrdinalIgnoreCase))
            {
                var core = Browser.CoreWebView2!;
                await core.ExecuteScriptAsync(
                    "location.href='https://www.youtube.com/watch?v=jNQXAC9IVRw'");
                await Task.Delay(14000);
                var scrolled = await core.ExecuteScriptAsync(
                    "(function(){var b=document.getElementById('ytub-download-action');if(!b)return 'missing';b.scrollIntoView({block:'center'});return 'ok';})()");
                await Task.Delay(900);
                var opened = await core.ExecuteScriptAsync(
                    "window.YtUnblock&&window.YtUnblock._debug.toggleQuality?window.YtUnblock._debug.toggleQuality():'missing'");
                _log.Info($"Downloads quality menu: scroll={scrolled} menu={opened}");
                await Task.Delay(1300);
            }
            else if (string.Equals(_screenshotView, "download-360", StringComparison.OrdinalIgnoreCase))
            {
                _downloads.Delete("aqz-KE-bpKQ_360", out _);
                var started = _downloads.Start(
                    "aqz-KE-bpKQ",
                    "Big Buck Bunny 60fps 4K - Official Blender Foundation Short Film",
                    "Blender",
                    360,
                    _proxyPort,
                    out var startMessage);
                _log.Info($"QA download-360 start: {started} | {startMessage} | ffmpeg {ToolLocator.FindFfmpeg() ?? "not found"}");
                DownloadItem? result = null;
                var finishBy = DateTime.UtcNow.AddSeconds(60);
                while (DateTime.UtcNow < finishBy)
                {
                    result = _downloads.Find("aqz-KE-bpKQ_360");
                    if (result is null
                        || result.Status is DownloadItem.StatusReady
                            or DownloadItem.StatusError
                            or DownloadItem.StatusSkippedTooLarge)
                    {
                        break;
                    }

                    await Task.Delay(500);
                }

                _log.Info(
                    $"QA download-360 result: {result?.Status ?? "missing"} | " +
                    $"{DownloadService.FormatBytes(result?.Bytes ?? 0)} | {result?.Error ?? ""}");
                await Browser.CoreWebView2!.ExecuteScriptAsync(
                    "window.YtUnblock&&window.YtUnblock._debug.openDownloads()");
                await Task.Delay(1200);
            }
            else if (string.Equals(_screenshotView, "download-1080", StringComparison.OrdinalIgnoreCase))
            {
                _downloads.Delete("aqz-KE-bpKQ_1080", out _);
                var started = _downloads.Start(
                    "aqz-KE-bpKQ",
                    "Big Buck Bunny 60fps 4K - Official Blender Foundation Short Film",
                    "Blender",
                    1080,
                    _proxyPort,
                    out var startMessage);
                _log.Info($"QA download-1080 start: {started} | {startMessage} | ffmpeg {ToolLocator.FindFfmpeg() ?? "not found"}");
                DownloadItem? result = null;
                var finishBy = DateTime.UtcNow.AddSeconds(40);
                while (DateTime.UtcNow < finishBy)
                {
                    result = _downloads.Find("aqz-KE-bpKQ_1080");
                    if (result is null
                        || result.Status is DownloadItem.StatusReady
                            or DownloadItem.StatusError
                            or DownloadItem.StatusSkippedTooLarge)
                    {
                        break;
                    }

                    await Task.Delay(500);
                }

                _log.Info(
                    $"QA download-1080 result: {result?.Status ?? "missing"} | " +
                    $"{DownloadService.FormatBytes(result?.Bytes ?? 0)} | {result?.Error ?? ""}");
                await Browser.CoreWebView2!.ExecuteScriptAsync(
                    "window.YtUnblock&&window.YtUnblock._debug.openDownloads()");
                await Task.Delay(1200);
            }
            else if (string.Equals(_screenshotView, "download-progress", StringComparison.OrdinalIgnoreCase))
            {
                _downloads.Delete("aqz-KE-bpKQ_360", out _);
                _downloads.Delete("aqz-KE-bpKQ_1080", out _);
                var started = _downloads.Start(
                    "aqz-KE-bpKQ",
                    "Big Buck Bunny 60fps 4K - Official Blender Foundation Short Film",
                    "Blender",
                    1080,
                    _proxyPort,
                    out var message);
                _log.Info($"QA download progress start: {started} | {message}");
                await Task.Delay(4000);
                await Browser.CoreWebView2!.ExecuteScriptAsync(
                    "window.YtUnblock&&window.YtUnblock._debug.open()");
                await Task.Delay(1500);
                var scrolled = await Browser.CoreWebView2!.ExecuteScriptAsync(
                    "window.YtUnblock&&window.YtUnblock._debug.scrollDownloads?window.YtUnblock._debug.scrollDownloads():'missing'");
                _log.Info($"QA download progress scroll: {scrolled}");
                await Task.Delay(1200);
            }
            else if (string.Equals(_screenshotView, "download-test", StringComparison.OrdinalIgnoreCase))
            {
                _downloads.Delete("jNQXAC9IVRw_360", out _);
                var core = Browser.CoreWebView2!;
                await core.ExecuteScriptAsync(
                    "location.href='https://www.youtube.com/watch?v=jNQXAC9IVRw'");
                await Task.Delay(14000);
                await core.ExecuteScriptAsync(
                    "(function(){var b=document.getElementById('ytub-download-action');if(b)b.scrollIntoView({block:'center'});return !!b;})()");
                await Task.Delay(700);
                var opened = await core.ExecuteScriptAsync(
                    "window.YtUnblock&&window.YtUnblock._debug.toggleQuality?window.YtUnblock._debug.toggleQuality():'missing'");
                await Task.Delay(500);
                var picked = await core.ExecuteScriptAsync(
                    "window.YtUnblock&&window.YtUnblock._debug.clickQuality?window.YtUnblock._debug.clickQuality(360):'missing'");
                _log.Info($"QA download via UI: menu={opened} pick={picked}");

                var downloadDeadline = DateTime.UtcNow.AddSeconds(75);
                DownloadItem? result = null;
                while (DateTime.UtcNow < downloadDeadline)
                {
                    result = _downloads.Find("jNQXAC9IVRw_360");
                    if (result is null
                        || result.Status is DownloadItem.StatusReady or DownloadItem.StatusError)
                    {
                        break;
                    }

                    await Task.Delay(500);
                }

                _log.Info(
                    $"QA download test result: {result?.Status ?? "missing"} | " +
                    $"{DownloadService.FormatBytes(result?.Bytes ?? 0)} | {result?.Error ?? ""} | {result?.FilePath ?? ""}");

                await Task.Delay(600);
                await Browser.CoreWebView2!.ExecuteScriptAsync(
                    "window.YtUnblock&&window.YtUnblock._debug.openDownloads()");
                await Task.Delay(2200);
            }
            else if (string.Equals(_screenshotView, "downloads", StringComparison.OrdinalIgnoreCase))
            {
                await Task.Delay(5000);
                await Browser.CoreWebView2!.ExecuteScriptAsync(
                    "window.YtUnblock&&window.YtUnblock._debug.openDownloads()");
                await Task.Delay(1500);
            }
            else if (string.Equals(_screenshotView, "downloads-empty", StringComparison.OrdinalIgnoreCase))
            {
                await Task.Delay(5000);
                await Browser.CoreWebView2!.ExecuteScriptAsync(
                    "window.YtUnblock&&window.YtUnblock._debug.openDownloadsEmpty()");
                await Task.Delay(900);
            }
            else if (string.Equals(_screenshotView, "player", StringComparison.OrdinalIgnoreCase)
                     || string.Equals(_screenshotView, "player-offline", StringComparison.OrdinalIgnoreCase))
            {
                await Task.Delay(3000);
                var item = _downloads.Snapshot()
                    .FirstOrDefault(entry => entry.Status == DownloadItem.StatusReady);
                if (item is not null)
                {
                    OpenDownloadedFile(item.Id);
                    _log.Info($"QA player: opened {item.Id} at {_media.PlayerUrl(item.Id)}");
                    await Task.Delay(6000);

                    if (string.Equals(_screenshotView, "player-offline", StringComparison.OrdinalIgnoreCase))
                    {
                        await _winws.StopAsync();
                        _log.Info("QA player offline: bypass stopped, waiting for playback");
                        await Task.Delay(4000);
                    }

                    var state = await Browser.CoreWebView2!.ExecuteScriptAsync(
                        "(function(){var v=document.querySelector('video');" +
                        "if(!v)return 'no-video';" +
                        "return JSON.stringify({t:Math.round(v.currentTime*10)/10,d:Math.round(v.duration*10)/10," +
                        "paused:v.paused,ready:v.readyState,error:v.error?v.error.code:0,src:v.currentSrc});})()");
                    _log.Info($"QA player video state: {state}");
                }
                else
                {
                    _log.Warn("QA player: no ready download found");
                }
            }
            else if (string.Equals(_screenshotView, "download-cancel", StringComparison.OrdinalIgnoreCase))
            {
                _downloads.Delete("aqz-KE-bpKQ_1080", out _);
                var started = _downloads.Start(
                    "aqz-KE-bpKQ",
                    "Big Buck Bunny 60fps 4K - Official Blender Foundation Short Film",
                    "Blender",
                    1080,
                    _proxyPort,
                    out var message);
                _log.Info($"QA download cancel start: {started} | {message}");
                await Task.Delay(5000);
                _downloads.Cancel("aqz-KE-bpKQ_1080");
                _log.Info("QA download cancel: requested");

                var cancelDeadline = DateTime.UtcNow.AddSeconds(15);
                DownloadItem? paused = null;
                while (DateTime.UtcNow < cancelDeadline)
                {
                    paused = _downloads.Find("aqz-KE-bpKQ_1080");
                    if (paused is null || paused.Status == DownloadItem.StatusPaused)
                    {
                        break;
                    }

                    await Task.Delay(300);
                }

                _log.Info($"QA download cancel state: {paused?.Status ?? "missing"}");

                await Browser.CoreWebView2!.ExecuteScriptAsync(
                    "window.YtUnblock&&window.YtUnblock._debug.openDownloads()");
                await Task.Delay(1500);
            }
            else if (string.Equals(_screenshotView, "download-resume", StringComparison.OrdinalIgnoreCase))
            {
                await Task.Delay(5000);
                var core = Browser.CoreWebView2!;
                await core.ExecuteScriptAsync(
                    "window.YtUnblock&&window.YtUnblock._debug.openDownloads()");
                await Task.Delay(1200);
                var before = _downloads.Find("aqz-KE-bpKQ_1080");
                var clicked = await core.ExecuteScriptAsync(
                    "window.YtUnblock&&window.YtUnblock._debug.clickResume?window.YtUnblock._debug.clickResume('aqz-KE-bpKQ_1080'):'missing'");
                _log.Info(
                    $"QA resume click: {clicked} | before={before?.Status ?? "missing"} " +
                    $"{DownloadService.FormatBytes(before?.Bytes ?? 0)}");
                await Task.Delay(6000);
                var after = _downloads.Find("aqz-KE-bpKQ_1080");
                _log.Info($"QA resume state: {after?.Status ?? "missing"} {Math.Round(after?.Percent ?? 0)}%");
            }
            else if (string.Equals(_screenshotView, "download-delete", StringComparison.OrdinalIgnoreCase))
            {
                _downloads.Delete("aqz-KE-bpKQ_1080", out _);
                await Task.Delay(5000);
                var core = Browser.CoreWebView2!;
                await core.ExecuteScriptAsync(
                    "window.YtUnblock&&window.YtUnblock._debug.openDownloads()");
                await Task.Delay(1200);
                var clicked = await core.ExecuteScriptAsync(
                    "window.YtUnblock&&window.YtUnblock._debug.clickDelete?window.YtUnblock._debug.clickDelete('jNQXAC9IVRw_360'):'missing'");
                _log.Info($"QA delete click: {clicked}");
                await Task.Delay(1800);
            }
            else if (string.Equals(_screenshotView, "download-shutdown", StringComparison.OrdinalIgnoreCase))
            {
                var started = _downloads.Start(
                    "aqz-KE-bpKQ",
                    "Big Buck Bunny 60fps 4K - Official Blender Foundation Short Film",
                    "Blender",
                    1080,
                    _proxyPort,
                    out var message);
                _log.Info($"QA shutdown-download start: {started} | {message}");
                await Task.Delay(1500);
            }
            else if (string.Equals(_screenshotView, "download-cancel-repeat", StringComparison.OrdinalIgnoreCase))
            {
                _downloads.Delete("jNQXAC9IVRw_360", out _);
                var started = _downloads.Start(
                    "jNQXAC9IVRw",
                    "Me at the zoo",
                    "jawed",
                    360,
                    _proxyPort,
                    out var message);
                _log.Info($"QA cancel-repeat start: {started} | {message}");
                await Task.Delay(1200);
                _downloads.Cancel("jNQXAC9IVRw_360");

                var pauseDeadline = DateTime.UtcNow.AddSeconds(12);
                DownloadItem? paused = null;
                while (DateTime.UtcNow < pauseDeadline)
                {
                    paused = _downloads.Find("jNQXAC9IVRw_360");
                    if (paused is null || paused.Status == DownloadItem.StatusPaused)
                    {
                        break;
                    }

                    await Task.Delay(200);
                }

                _log.Info($"QA cancel-repeat paused: {paused?.Status ?? "missing"}");

                var resumed = _downloads.Resume("jNQXAC9IVRw_360", _proxyPort, out var resumeMessage);
                _log.Info($"QA cancel-repeat resume: {resumed} | {resumeMessage}");

                var readyDeadline = DateTime.UtcNow.AddSeconds(60);
                DownloadItem? done = null;
                while (DateTime.UtcNow < readyDeadline)
                {
                    done = _downloads.Find("jNQXAC9IVRw_360");
                    if (done is null || done.Status is DownloadItem.StatusReady or DownloadItem.StatusError)
                    {
                        break;
                    }

                    await Task.Delay(300);
                }

                _log.Info(
                    $"QA cancel-repeat result: {done?.Status ?? "missing"} | " +
                    $"{DownloadService.FormatBytes(done?.Bytes ?? 0)} | {done?.Error ?? ""}");
                await Task.Delay(500);
            }
            else if (string.Equals(_screenshotView, "download-cleanup", StringComparison.OrdinalIgnoreCase))
            {
                var removed = _downloads.Delete("aqz-KE-bpKQ_1080", out var cleanupMessage);
                _log.Info($"QA download cleanup: {removed} | {cleanupMessage}");
                await Task.Delay(500);
            }
            else if (string.Equals(_screenshotView, "delete-own", StringComparison.OrdinalIgnoreCase))
            {
                await RunDeleteOwnQaAsync();
            }
            else if (string.Equals(_screenshotView, "size-postmerge", StringComparison.OrdinalIgnoreCase))
            {
                await RunPostMergeSizeQaAsync();
            }
            else if (string.Equals(_screenshotView, "auto-progress", StringComparison.OrdinalIgnoreCase))
            {
                await RunAutoProgressQaAsync();
            }
            else if (string.Equals(_screenshotView, "auto-download", StringComparison.OrdinalIgnoreCase))
            {
                await RunAutoDownloadQaAsync();
            }
            else if (string.Equals(_screenshotView, "auto-delete", StringComparison.OrdinalIgnoreCase))
            {
                await RunAutoDeleteQaAsync();
            }
            else if (string.Equals(_screenshotView, "auto-off", StringComparison.OrdinalIgnoreCase))
            {
                await RunAutoOffQaAsync();
            }
            else if (string.Equals(_screenshotView, "auto-large", StringComparison.OrdinalIgnoreCase))
            {
                await RunAutoLargeQaAsync();
            }

            await Task.Delay(500);

            var fullPath = Path.GetFullPath(path);
            var directory = Path.GetDirectoryName(fullPath);
            if (!string.IsNullOrEmpty(directory))
            {
                Directory.CreateDirectory(directory);
            }

            var dpi = VisualTreeHelper.GetDpi(this);
            var pixelWidth = Math.Max(1, (int)Math.Round(ActualWidth * dpi.DpiScaleX));
            var pixelHeight = Math.Max(1, (int)Math.Round(ActualHeight * dpi.DpiScaleY));

            var chrome = new RenderTargetBitmap(
                pixelWidth,
                pixelHeight,
                96 * dpi.DpiScaleX,
                96 * dpi.DpiScaleY,
                PixelFormats.Pbgra32);
            chrome.Render(this);

            BitmapSource? pagePreview = null;
            if (Browser.Visibility == Visibility.Visible
                && Browser.CoreWebView2 is not null
                && Browser.ActualWidth > 0
                && Browser.ActualHeight > 0)
            {
                try
                {
                    using var stream = new MemoryStream();
                    await Browser.CoreWebView2.CapturePreviewAsync(
                        CoreWebView2CapturePreviewImageFormat.Png,
                        stream);
                    stream.Position = 0;
                    var frame = BitmapFrame.Create(stream, BitmapCreateOptions.None, BitmapCacheOption.OnLoad);
                    frame.Freeze();
                    pagePreview = frame;
                }
                catch (Exception ex)
                {
                    _log.Warn($"WebView2 preview capture failed: {ex.Message}");
                }
            }

            var visual = new DrawingVisual();
            using (var dc = visual.RenderOpen())
            {
                dc.DrawImage(chrome, new Rect(0, 0, ActualWidth, ActualHeight));
                if (pagePreview is not null)
                {
                    var origin = Browser.TranslatePoint(new Point(0, 0), this);
                    dc.DrawImage(pagePreview, new Rect(origin.X, origin.Y, Browser.ActualWidth, Browser.ActualHeight));
                }
            }

            var final = new RenderTargetBitmap(
                pixelWidth,
                pixelHeight,
                96 * dpi.DpiScaleX,
                96 * dpi.DpiScaleY,
                PixelFormats.Pbgra32);
            final.Render(visual);

            var encoder = new PngBitmapEncoder();
            encoder.Frames.Add(BitmapFrame.Create(final));
            using (var stream = File.Create(fullPath))
            {
                encoder.Save(stream);
            }

            _log.Info($"Screenshot saved: {fullPath} ({pixelWidth}x{pixelHeight})");
        }
        catch (Exception ex)
        {
            _log.Error("Screenshot mode failed", ex);
        }
        finally
        {
            CleanupForExit();
            System.Windows.Application.Current.Shutdown();
        }
    }

    private async Task RunAutotuneQaAsync()
    {
        await Task.Delay(3000);
        _log.Info("QA autotune: starting full run");
        await BeginProbeAsync();
        await Task.Delay(1200);

        var path = _profiles.PathFor(_network.Fingerprint);
        if (File.Exists(path))
        {
            _log.Info($"QA autotune profile path: {path}");
            _log.Info($"QA autotune profile: {File.ReadAllText(path).Replace("\r", " ").Replace("\n", " ")}");
        }
        else
        {
            _log.Warn($"QA autotune profile missing: {path}");
        }
    }

    /// <summary>
    /// QA for BUG-05/60/80/82: five in-page transitions without a reload,
    /// duplicate-card check, then a real timeupdate at 90% of the current video.
    /// </summary>
    private async Task RunSpaQaAsync()
    {
        var core = Browser.CoreWebView2;
        if (core is null)
        {
            return;
        }

        await Task.Delay(7000);

        for (var step = 1; step <= 5; step++)
        {
            var clicked = await core.ExecuteScriptAsync(
                "(function(){var cur=new URL(location.href).searchParams.get('v');" +
                "var links=Array.prototype.slice.call(document.querySelectorAll('a[href*=\"/watch?v=\"]'));" +
                "var a=links.find(function(x){try{var v=new URL(x.href,location.origin).searchParams.get('v');" +
                "return v&&v!==cur&&x.closest('ytd-rich-item-renderer,ytd-video-renderer,ytd-compact-video-renderer,yt-lockup-view-model');}" +
                "catch(e){return false;}});" +
                "if(!a)return 'no-card';a.click();return 'clicked';})()");
            _log.Info($"QA SPA step {step}: {clicked}");
            await Task.Delay(4500);

            var state = await core.ExecuteScriptAsync(
                "JSON.stringify((function(){var a=Array.from(document.querySelectorAll('.ytub-card-actions'));" +
                "var ids=a.map(function(x){return x.dataset.videoId;});" +
                "return {href:location.href,cards:a.length,ids:ids,dupes:ids.length-new Set(ids).size};})())");
            _log.Info($"QA SPA state {step}: {state}");
        }

        var added = await core.ExecuteScriptAsync(
            "window.YtUnblock&&window.YtUnblock._debug.ensureDeferred?window.YtUnblock._debug.ensureDeferred():'missing'");
        _log.Info($"QA SPA deferred: {added}");
        await Task.Delay(1200);

        var before = await core.ExecuteScriptAsync(
            "JSON.stringify(window.YtUnblock._debug.progress())");
        _log.Info($"QA SPA progress before seek: {before}");

        var seek = await core.ExecuteScriptAsync(
            "window.YtUnblock&&window.YtUnblock._debug.seekToRatio?window.YtUnblock._debug.seekToRatio(0.95):'missing'");
        _log.Info($"QA SPA seek: {seek}");
        await Task.Delay(2500);

        var progress = await core.ExecuteScriptAsync(
            "JSON.stringify(window.YtUnblock._debug.progress())");
        _log.Info($"QA SPA progress after real timeupdate: {progress}");
        var menu = await core.ExecuteScriptAsync(
            "window.YtUnblock&&window.YtUnblock._debug.openCardMenu?window.YtUnblock._debug.openCardMenu(0):'missing'");
        _log.Info($"QA SPA card menu: {menu}");
        await Task.Delay(1200);
        var items = await core.ExecuteScriptAsync(
            "JSON.stringify(window.YtUnblock._debug.cardMenuLabels?window.YtUnblock._debug.cardMenuLabels():[])");
        _log.Info($"QA SPA card menu items: {items}");
    }

    private async Task RunDeleteOwnQaAsync()
    {
        const string videoId = "aqz-KE-bpKQ";
        var folder = Path.Combine(_downloads.Folder, videoId);
        Directory.CreateDirectory(folder);
        var userFile = Path.Combine(folder, "keep-me.txt");
        await File.WriteAllTextAsync(userFile, "user file, not owned by the downloader");

        var deleted = _downloads.Delete($"{videoId}_360", out var message);
        var kept = File.Exists(userFile);
        var folderExists = Directory.Exists(folder);
        _log.Info(
            $"QA delete-own: deleted={deleted} ({message}) | userFileKept={kept} | folderExists={folderExists}");

        try
        {
            File.Delete(userFile);
        }
        catch
        {
            // QA artifact only
        }

        await Browser.CoreWebView2!.ExecuteScriptAsync(
            "window.YtUnblock&&window.YtUnblock._debug.openDownloads()");
        await Task.Delay(1200);
    }

    private async Task RunPostMergeSizeQaAsync()
    {
        const string videoId = "aqz-KE-bpKQ";
        _downloads.Delete($"{videoId}_1080", out _);
        _settings.AutoDownloadDeferred = true;
        _settings.AutoDownloadQuality = 1080;
        // Video and audio streams are each below this limit, while the merged
        // file is larger: exactly the BUG-93 case.
        _settings.AutoDownloadMaxMB = 130;

        var started = _downloads.Start(
            videoId,
            "Big Buck Bunny 60fps 4K - Official Blender Foundation Short Film",
            "Blender",
            1080,
            _proxyPort,
            out var message,
            auto: true,
            maxSizeMb: 130);
        _log.Info($"QA post-merge size start: {started} | {message} | limit 130 MB");

        DownloadItem? result = null;
        var finishBy = DateTime.UtcNow.AddSeconds(120);
        while (DateTime.UtcNow < finishBy)
        {
            result = _downloads.Find($"{videoId}_1080");
            if (result is null
                || result.Status is DownloadItem.StatusReady
                    or DownloadItem.StatusError
                    or DownloadItem.StatusSkippedTooLarge)
            {
                break;
            }

            await Task.Delay(500);
        }

        var path = Path.Combine(_downloads.Folder, videoId, "1080.mp4");
        _log.Info(
            $"QA post-merge size result: {result?.Status ?? "missing"} | " +
            $"bytes={result?.Bytes ?? 0} | fileExists={File.Exists(path)} | error={result?.Error ?? ""}");

        _settings.AutoDownloadQuality = 720;
        _settings.AutoDownloadMaxMB = 500;
        await Browser.CoreWebView2!.ExecuteScriptAsync(
            "window.YtUnblock&&window.YtUnblock._debug.openDownloads()");
        await Task.Delay(1200);
    }

    private async Task RunAutoProgressQaAsync()
    {
        const string videoId = "uYtBzUYkzAY";
        _settings.AutoDownloadDeferred = true;
        _settings.AutoDownloadQuality = 720;
        _settings.AutoDownloadMaxMB = 500;

        await SendDeferredAsync(new
        {
            op = "add",
            video = new
            {
                videoId,
                title = "НОВОЕ ДЛС ЗА РУМЫНИЮ ОЧЕНЬ СТРАННОЕ | HOI 4: To The Bitter End",
                channel = "Apatia",
                thumbnailUrl = $"https://i.ytimg.com/vi/{videoId}/mqdefault.jpg",
                durationSec = 1405.1
            }
        });

        var deadline = DateTime.UtcNow.AddSeconds(30);
        DownloadItem? item = null;
        while (DateTime.UtcNow < deadline)
        {
            item = _downloads.Snapshot().FirstOrDefault(entry =>
                string.Equals(entry.VideoId, videoId, StringComparison.Ordinal)
                && entry.Status == DownloadItem.StatusDownloading);
            if (item is not null && item.Percent > 1)
            {
                break;
            }

            await Task.Delay(500);
        }

        _log.Info(
            $"QA auto-progress: status={item?.Status ?? "missing"} percent={Math.Round(item?.Percent ?? 0)}% " +
            $"phase={item?.Phase ?? ""} speed={item?.Speed ?? ""} eta={item?.Eta ?? ""}");

        await Browser.CoreWebView2!.ExecuteScriptAsync(
            "window.YtUnblock&&window.YtUnblock._debug.openDeferred()");
        await Task.Delay(1500);
    }

    private async Task RunAutoDownloadQaAsync()
    {
        const string videoId = "jNQXAC9IVRw";
        var quality = NormalizeQuality(_settings.AutoDownloadQuality);

        await SendDeferredAsync(new
        {
            op = "add",
            video = new
            {
                videoId,
                title = "Me at the zoo",
                channel = "jawed",
                thumbnailUrl = $"https://i.ytimg.com/vi/{videoId}/mqdefault.jpg",
                durationSec = 19.0
            }
        });

        var item = await WaitForDownloadAsync(videoId, quality, TimeSpan.FromSeconds(90));
        var path = item?.FilePath ?? "";
        var exists = !string.IsNullOrEmpty(path) && File.Exists(path);
        _log.Info(
            $"QA auto-download: setting={_settings.AutoDownloadDeferred} quality={quality} " +
            $"limit={_settings.AutoDownloadMaxMB} MB | status={item?.Status ?? "missing"} | " +
            $"bytes={item?.Bytes ?? 0} ({DownloadService.FormatBytes(item?.Bytes ?? 0)}) | " +
            $"fileExists={exists} | error={item?.Error ?? ""}");

        if (exists)
        {
            _log.Info($"QA auto-download file length: {new FileInfo(path).Length} bytes at {path}");
        }

        await Browser.CoreWebView2!.ExecuteScriptAsync(
            "window.YtUnblock&&window.YtUnblock._debug.openDeferred()");
        await Task.Delay(1200);
    }

    private async Task RunAutoDeleteQaAsync()
    {
        const string videoId = "jNQXAC9IVRw";
        var quality = NormalizeQuality(_settings.AutoDownloadQuality);

        var ready = _downloads.Snapshot().FirstOrDefault(item =>
            string.Equals(item.VideoId, videoId, StringComparison.Ordinal)
            && item.Quality == quality
            && item.Status == DownloadItem.StatusReady
            && File.Exists(item.FilePath));
        if (ready is null)
        {
            _downloads.Start(videoId, "Me at the zoo", "jawed", quality, _proxyPort, out _, auto: true,
                maxSizeMb: ClampMaxMb(_settings.AutoDownloadMaxMB));
            ready = await WaitForDownloadAsync(videoId, quality, TimeSpan.FromSeconds(90));
        }

        if (!_deferred.Contains(videoId))
        {
            _deferred.Add(new DeferredVideo
            {
                VideoId = videoId,
                Title = "Me at the zoo",
                Channel = "jawed",
                ThumbnailUrl = $"https://i.ytimg.com/vi/{videoId}/mqdefault.jpg",
                DurationSec = 19.0
            });
        }

        _settings.DeleteWatchedDownloads = true;
        var folder = Path.Combine(_downloads.Folder, videoId);
        var beforeFiles = Directory.Exists(folder) ? Directory.GetFiles(folder).Length : 0;
        var beforeEntries = _downloads.Snapshot().Count(item => item.VideoId == videoId);

        await SendDeferredAsync(new
        {
            op = "progress",
            videoId,
            durationSec = 19.0,
            positionSec = 18.2,
            watchedSec = 18.2
        });

        var folderExists = Directory.Exists(folder);
        var afterFiles = folderExists ? Directory.GetFiles(folder).Length : 0;
        var afterEntries = _downloads.Snapshot().Count(item => item.VideoId == videoId);
        _log.Info(
            $"QA auto-delete: before entries={beforeEntries} files={beforeFiles} | " +
            $"after deferredContains={_deferred.Contains(videoId)} folderExists={folderExists} " +
            $"files={afterFiles} entries={afterEntries} | deleteSetting={_settings.DeleteWatchedDownloads}");
        _log.Info($"QA auto-delete toast text: filesDeleted={_deferredEvent?.FilesDeleted}");

        await Browser.CoreWebView2!.ExecuteScriptAsync(
            "window.YtUnblock&&window.YtUnblock._debug.openDeferred()");
        await Task.Delay(700);
    }

    private async Task RunAutoOffQaAsync()
    {
        const string uncheckedVideoId = "aqz-KE-bpKQ";
        _settings.AutoDownloadDeferred = false;
        await SendDeferredAsync(new
        {
            op = "add",
            video = new
            {
                videoId = uncheckedVideoId,
                title = "Big Buck Bunny",
                channel = "Blender",
                thumbnailUrl = $"https://i.ytimg.com/vi/{uncheckedVideoId}/mqdefault.jpg",
                durationSec = 634.6
            }
        });

        await Task.Delay(3000);
        var downloadsForVideo = _downloads.Snapshot()
            .Count(item => string.Equals(item.VideoId, uncheckedVideoId, StringComparison.Ordinal));
        _log.Info(
            $"QA auto-download off: deferredContains={_deferred.Contains(uncheckedVideoId)} " +
            $"downloadsForVideo={downloadsForVideo} (expected 0)");
        await SendDeferredAsync(new { op = "remove", videoId = uncheckedVideoId });
        _settings.AutoDownloadDeferred = true;

        const string videoId = "jNQXAC9IVRw";
        var ready = _downloads.Snapshot().FirstOrDefault(item =>
            string.Equals(item.VideoId, videoId, StringComparison.Ordinal)
            && item.Status == DownloadItem.StatusReady
            && File.Exists(item.FilePath));
        if (ready is null)
        {
            _downloads.Start(videoId, "Me at the zoo", "jawed", 360, _proxyPort, out _);
            await WaitForDownloadAsync(videoId, 360, TimeSpan.FromSeconds(90));
        }

        if (!_deferred.Contains(videoId))
        {
            _deferred.Add(new DeferredVideo
            {
                VideoId = videoId,
                Title = "Me at the zoo",
                Channel = "jawed",
                ThumbnailUrl = $"https://i.ytimg.com/vi/{videoId}/mqdefault.jpg",
                DurationSec = 19.0
            });
        }

        _settings.DeleteWatchedDownloads = false;
        await SendDeferredAsync(new
        {
            op = "progress",
            videoId,
            durationSec = 19.0,
            positionSec = 18.2,
            watchedSec = 18.2
        });

        var folder = Path.Combine(_downloads.Folder, videoId);
        var filesKept = Directory.Exists(folder) ? Directory.GetFiles(folder).Length : 0;
        var readyKept = _downloads.Snapshot().Any(item =>
            string.Equals(item.VideoId, videoId, StringComparison.Ordinal)
            && item.Status == DownloadItem.StatusReady
            && File.Exists(item.FilePath));
        _log.Info(
            $"QA auto-delete off: deferredContains={_deferred.Contains(videoId)} (expected false) " +
            $"readyKept={readyKept} folderFiles={filesKept} | deleteSetting=false");

        // Restore the safe default instead of forcing the opt-in setting back on.
        _settings.DeleteWatchedDownloads = false;
        await PushStateAsync();
        await Task.Delay(500);
    }

    private async Task RunAutoLargeQaAsync()
    {
        const string videoId = "uYtBzUYkzAY";
        _settings.AutoDownloadMaxMB = 50;
        await SendDeferredAsync(new
        {
            op = "add",
            video = new
            {
                videoId,
                title = "НОВОЕ ДЛС ЗА РУМЫНИЮ ОЧЕНЬ СТРАННОЕ | HOI 4: To The Bitter End",
                channel = "Apatia",
                thumbnailUrl = $"https://i.ytimg.com/vi/{videoId}/mqdefault.jpg",
                durationSec = 1405.1
            }
        });

        var item = await WaitForDownloadAsync(videoId, 720, TimeSpan.FromSeconds(75));
        _log.Info(
            $"QA auto-large: limit={_settings.AutoDownloadMaxMB} MB | status={item?.Status ?? "missing"} | " +
            $"deferredContains={_deferred.Contains(videoId)} | error={item?.Error ?? ""}");

        await Browser.CoreWebView2!.ExecuteScriptAsync(
            "window.YtUnblock&&window.YtUnblock._debug.openDeferred()");
        await Task.Delay(900);
        _settings.AutoDownloadMaxMB = 500;
    }

    private async Task<DownloadItem?> WaitForDownloadAsync(string videoId, int quality, TimeSpan timeout)
    {
        var deadline = DateTime.UtcNow + timeout;
        DownloadItem? item = null;
        while (DateTime.UtcNow < deadline)
        {
            item = _downloads.Snapshot().FirstOrDefault(entry =>
                string.Equals(entry.VideoId, videoId, StringComparison.Ordinal) && entry.Quality == quality);
            if (item is not null
                && item.Status is DownloadItem.StatusReady
                    or DownloadItem.StatusError
                    or DownloadItem.StatusSkippedTooLarge)
            {
                break;
            }

            await Task.Delay(500);
        }

        return item;
    }

    private async Task SendDeferredAsync(object payload)
    {
        var json = JsonSerializer.Serialize(payload);
        using var document = JsonDocument.Parse(json);
        await HandleDeferredAsync(document.RootElement);
    }

    private void OnClosing(object? sender, CancelEventArgs e)
    {
        // With the tray enabled, closing the window is "hide", not "exit".
        // Windows shutdown raises SessionEnding first, which clears the flag.
        if (_settings.MinimizeToTray && !_exitRequested)
        {
            e.Cancel = true;
            ForceLeaveFullScreen(restoreWindowState: false);
            Hide();
            _log.Info("Window hidden to tray (close setting)");
            return;
        }

        CleanupForExit();
    }

    /// <summary>
    /// Shared shutdown path for window close, tray exit, elevated relaunch and
    /// session end. Idempotent; stops timers, cancels probes, flushes deferred
    /// state, stops yt-dlp/ffmpeg children, the media server, the tray icon,
    /// the loopback proxy and the bypass controller.
    /// </summary>
    private void CleanupForExit()
    {
        if (_cleanupDone)
        {
            return;
        }

        _cleanupDone = true;
        _exitRequested = true;
        _autotune.RestoreOnCancel = false;
        try
        {
            _probeCts?.Cancel();
        }
        catch (ObjectDisposedException)
        {
            // the probe already finished
        }

        try
        {
            _navRetryCts?.Cancel();
        }
        catch (ObjectDisposedException)
        {
            // navigation retry already finished
        }

        try
        {
            _updateCts.Cancel();
        }
        catch (ObjectDisposedException)
        {
            // update check already finished
        }

        _statusTimer.Stop();
        _pushTimer.Stop();
        _pushDirty = false;
        _monitor?.Dispose();
        _monitor = null;

        _log.Info("=== YtUnblock shutting down ===");
        try
        {
            _deferred.Flush();
        }
        catch (Exception ex)
        {
            _log.Warn($"Deferred flush failed: {ex.GetType().Name}: {ex.Message}");
        }

        try
        {
            _downloads.Shutdown();
        }
        catch (Exception ex)
        {
            _log.Warn($"Download shutdown failed: {ex.GetType().Name}: {ex.Message}");
        }

        try
        {
            _media.Dispose();
        }
        catch (Exception ex)
        {
            _log.Warn($"Media server stop failed: {ex.GetType().Name}: {ex.Message}");
        }

        try
        {
            _tray?.Dispose();
        }
        catch
        {
            // tray icon cleanup is best effort
        }

        _tray = null;
        _trayToggle = null;
        StopProxy();
        try
        {
            _winws.Dispose();
        }
        catch (Exception ex)
        {
            _log.Warn($"Bypass shutdown failed: {ex.GetType().Name}: {ex.Message}");
        }
    }

    protected override void OnSourceInitialized(EventArgs e)
    {
        base.OnSourceInitialized(e);

        try
        {
            var hwnd = new WindowInteropHelper(this).Handle;
            var enabled = 1;
            DwmSetWindowAttribute(hwnd, 20, ref enabled, sizeof(int));
        }
        catch (Exception ex)
        {
            _log.Warn($"Dark title bar is not available: {ex.Message}");
        }
    }

    [DllImport("dwmapi.dll")]
    private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attribute, ref int value, int size);
}

