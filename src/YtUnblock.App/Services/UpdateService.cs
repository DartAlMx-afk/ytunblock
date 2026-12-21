using System.Buffers;
using System.ComponentModel;
using System.Diagnostics;
using System.Globalization;
using System.Net;
using System.Net.Http;
using System.Reflection;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;
using System.Windows;
using System.Windows.Interop;
using YtUnblock.App.Models;
using MessageBox = System.Windows.MessageBox;

namespace YtUnblock.App.Services;

/// <summary>Validated update feed (update-windows.json).</summary>
public sealed record UpdateFeedInfo(
    string VersionName,
    Version Version,
    Uri MsiUri,
    string Sha256,
    long? Size,
    string Notes);

public enum UpdateOutcome
{
    UpToDate,
    UpdateAvailable,
    Busy,
    Cancelled,
    Started,
    Failed
}

public sealed record UpdateResult(UpdateOutcome Outcome, string Message);

/// <summary>
/// Manual Windows updater: reads update-windows.json, compares versions, downloads the MSI
/// into %TEMP%\YtUnblock\updates, verifies its SHA-256 and starts msiexec (UAC).
/// It never runs anything on startup and never starts an unverified file.
/// </summary>
public sealed class UpdateService
{
    public const string MetadataKey = "UpdateFeedUrl";

    public const string WindowTitle = "Обновление YtUnblock";

    public const string NotConfiguredMessage =
        "Адрес обновлений не задан. Укажите его в настройках (О программе) или соберите с -UpdateFeedUrl.";

    private const int MaxFeedBytes = 256 * 1024;
    private const int MaxNotesChars = 2000;
    private const int MaxUrlChars = 2048;
    private const long MaxDownloadBytes = 4L * 1024 * 1024 * 1024;
    private static readonly TimeSpan FeedTimeout = TimeSpan.FromSeconds(10);
    private static readonly TimeSpan ReadStallTimeout = TimeSpan.FromSeconds(60);
    private static readonly TimeSpan ProgressInterval = TimeSpan.FromMilliseconds(250);
    private static readonly Regex FeedVersionPattern = new(
        @"^\d{1,9}(\.\d{1,9}){1,3}$",
        RegexOptions.CultureInvariant | RegexOptions.Compiled);

    private readonly AppLogger _log;
    private readonly SemaphoreSlim _gate = new(1, 1);

    public UpdateService(AppLogger log)
    {
        _log = log;
    }

    /// <summary>Numeric version of the running build, without the +githash suffix.</summary>
    public static Version CurrentVersion { get; } = DetectCurrentVersion();

    /// <summary>Human-readable version of the running build, e.g. "1.2.2".</summary>
    public static string CurrentVersionText { get; } = FormatVersion(CurrentVersion);

    /// <summary>Default feed baked into the assembly via AssemblyMetadata (may be empty).</summary>
    public static string DefaultFeedUrl { get; } = ReadDefaultFeedUrl();

    public bool IsBusy => _gate.CurrentCount == 0;

    /// <summary>Configured URL wins; an empty setting falls back to the build-time default.</summary>
    public static string EffectiveFeedUrl(AppSettings? settings)
    {
        var configured = settings?.UpdateFeedUrl?.Trim() ?? "";
        return configured.Length > 0 ? configured : DefaultFeedUrl;
    }

    /// <summary>Accepts only absolute http/https URLs of a sane length.</summary>
    public static bool TryValidateFeedUrl(string? value, out Uri? uri)
    {
        uri = null;
        if (string.IsNullOrWhiteSpace(value))
        {
            return false;
        }

        var text = value.Trim();
        if (text.Length > MaxUrlChars || !Uri.TryCreate(text, UriKind.Absolute, out var parsed))
        {
            return false;
        }

        if (parsed.Scheme != Uri.UriSchemeHttp && parsed.Scheme != Uri.UriSchemeHttps)
        {
            return false;
        }

        if (string.IsNullOrEmpty(parsed.Host))
        {
            return false;
        }

        uri = parsed;
        return true;
    }

    /// <summary>
    /// Parses and validates update-windows.json:
    /// {"versionName":"1.2.3","msiUrl":"YtUnblock-Setup.msi","sha256":"&lt;64 hex&gt;","size":478170869,"notes":"..."}
    /// msiUrl may be relative to the feed URL or an absolute http/https URL; sha256 is mandatory.
    /// </summary>
    public static bool TryParseFeed(string json, Uri feedUri, out UpdateFeedInfo? info, out string error)
    {
        info = null;
        error = "";

        try
        {
            using var document = JsonDocument.Parse(json, new JsonDocumentOptions
            {
                AllowTrailingCommas = true,
                CommentHandling = JsonCommentHandling.Skip
            });
            var root = document.RootElement;
            if (root.ValueKind != JsonValueKind.Object)
            {
                error = "файл обновлений должен быть JSON-объектом.";
                return false;
            }

            if (!TryGetString(root, "versionName", out var versionName) || versionName.Length == 0)
            {
                error = "в фиде не указана версия (versionName).";
                return false;
            }

            if (versionName.Length > 32
                || !FeedVersionPattern.IsMatch(versionName)
                || !Version.TryParse(versionName, out var parsedVersion))
            {
                error = $"некорректная версия в фиде: «{Shorten(versionName, 40)}».";
                return false;
            }

            if (!TryGetString(root, "sha256", out var sha))
            {
                error = "в фиде не указана контрольная сумма sha256.";
                return false;
            }

            if (sha.Length != 64 || !sha.All(Uri.IsHexDigit))
            {
                error = "поле sha256 должно состоять из 64 шестнадцатеричных символов.";
                return false;
            }

            sha = sha.ToLowerInvariant();

            if (!TryGetString(root, "msiUrl", out var msiRaw) || msiRaw.Length == 0)
            {
                error = "в фиде не указан адрес установщика (msiUrl).";
                return false;
            }

            if (msiRaw.Length > MaxUrlChars
                || !TryResolveMsiUri(feedUri, msiRaw, out var msiUri)
                || msiUri is null)
            {
                error = "ссылка msiUrl должна вести на http:// или https://.";
                return false;
            }

            long? size = null;
            if (root.TryGetProperty("size", out var sizeElement) && sizeElement.ValueKind != JsonValueKind.Null)
            {
                if (sizeElement.ValueKind != JsonValueKind.Number
                    || !sizeElement.TryGetInt64(out var sizeValue)
                    || sizeValue <= 0)
                {
                    error = "поле size должно быть положительным целым числом (байты).";
                    return false;
                }

                if (sizeValue > MaxDownloadBytes)
                {
                    error = "размер обновления превышает допустимый предел.";
                    return false;
                }

                size = sizeValue;
            }

            var notes = "";
            if (root.TryGetProperty("notes", out var notesElement))
            {
                if (notesElement.ValueKind == JsonValueKind.String)
                {
                    notes = notesElement.GetString() ?? "";
                }
                else if (notesElement.ValueKind == JsonValueKind.Array)
                {
                    var lines = new List<string>();
                    foreach (var item in notesElement.EnumerateArray())
                    {
                        if (item.ValueKind != JsonValueKind.String)
                        {
                            continue;
                        }

                        var line = (item.GetString() ?? "").Trim();
                        if (line.Length > 0)
                        {
                            lines.Add(line);
                        }
                    }

                    notes = string.Join("\n", lines);
                }
                else if (notesElement.ValueKind != JsonValueKind.Null)
                {
                    error = "поле notes должно быть строкой или массивом строк.";
                    return false;
                }
            }

            notes = notes.Trim();
            if (notes.Length > MaxNotesChars)
            {
                notes = notes[..MaxNotesChars].TrimEnd() + "…";
            }

            info = new UpdateFeedInfo(
                versionName,
                NormalizeVersion(parsedVersion),
                msiUri,
                sha,
                size,
                notes);
            return true;
        }
        catch (JsonException)
        {
            error = "файл обновлений не является корректным JSON.";
            return false;
        }
    }

    /// <summary>
    /// Full manual flow: fetch feed, compare versions, ask the user, download, verify SHA-256,
    /// launch msiexec. Never throws for network/feed/install errors: they become a dialog and
    /// an <see cref="UpdateResult"/>. Cancellation (app exit) is silent.
    /// </summary>
    public async Task<UpdateResult> CheckAndUpdateAsync(
        Window? owner,
        AppSettings settings,
        Action<string>? onStatus,
        CancellationToken ct = default)
    {
        if (!_gate.Wait(0))
        {
            Report(onStatus, "Проверяем обновления… (проверка уже выполняется)");
            return new UpdateResult(UpdateOutcome.Busy, "Проверка обновлений уже выполняется.");
        }

        var phase = UpdatePhase.Check;
        try
        {
            _log.Info("Update check started");
            Report(onStatus, "Проверяем обновления…");

            var feedText = EffectiveFeedUrl(settings);
            if (feedText.Length == 0)
            {
                _log.Info("Update check skipped: update feed URL is not configured");
                Report(onStatus, "Адрес обновлений не задан.");
                ShowMessage(owner, NotConfiguredMessage, MessageBoxButton.OK, MessageBoxImage.Information, MessageBoxResult.OK);
                return new UpdateResult(UpdateOutcome.Failed, NotConfiguredMessage);
            }

            if (!TryValidateFeedUrl(feedText, out var feedUri) || feedUri is null)
            {
                return Fail(owner, onStatus, phase, "адрес источника должен быть полным http:// или https:// URL.");
            }

            var feed = await FetchFeedAsync(feedUri, ct);

            if (feed.Version <= CurrentVersion)
            {
                var upToDate = $"У вас последняя версия {CurrentVersionText}.";
                _log.Info($"Update check: up to date ({CurrentVersionText}); feed has {feed.VersionName}");
                Report(onStatus, upToDate);
                ShowMessage(owner, upToDate, MessageBoxButton.OK, MessageBoxImage.Information, MessageBoxResult.OK);
                return new UpdateResult(UpdateOutcome.UpToDate, upToDate);
            }

            _log.Info(
                $"Update check: available {feed.VersionName} (current {CurrentVersionText}, " +
                $"size {(feed.Size is long bytes ? bytes.ToString(CultureInfo.InvariantCulture) : "unknown")})");
            var available = $"Обновление доступно: {feed.VersionName}";
            Report(onStatus, available);

            var answer = ShowMessage(
                owner,
                BuildPrompt(feed),
                MessageBoxButton.YesNo,
                MessageBoxImage.Question,
                MessageBoxResult.Yes);
            if (answer != MessageBoxResult.Yes)
            {
                _log.Info("Update download declined by the user");
                Report(onStatus, available);
                return new UpdateResult(UpdateOutcome.UpdateAvailable, available);
            }

            phase = UpdatePhase.Download;
            Report(onStatus, "Скачивание обновления… 0%");
            var msiPath = await DownloadAndVerifyAsync(feed, onStatus, ct);

            phase = UpdatePhase.Install;
            Report(onStatus, "Запускаем установщик…");
            if (!LaunchInstaller(msiPath))
            {
                const string cancelled = "Установка отменена";
                _log.Info("Update installer cancelled in the UAC prompt");
                Report(onStatus, cancelled);
                return new UpdateResult(UpdateOutcome.Cancelled, cancelled);
            }

            const string started = "Установщик обновления запущен…";
            Report(onStatus, started);
            return new UpdateResult(UpdateOutcome.Started, started);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            _log.Info("Update check cancelled");
            Report(onStatus, "Проверка обновлений отменена.");
            return new UpdateResult(UpdateOutcome.Cancelled, "Проверка обновлений отменена.");
        }
        catch (UpdateException ex)
        {
            return Fail(owner, onStatus, phase, ex.Message);
        }
        catch (Exception ex)
        {
            _log.Error("Update check failed", ex);
            return Fail(owner, onStatus, phase, DescribeException(ex));
        }
        finally
        {
            _gate.Release();
        }
    }

    private static bool TryResolveMsiUri(Uri feedUri, string msiRaw, out Uri? msiUri)
    {
        msiUri = null;
        Uri? resolved;
        if (Uri.TryCreate(msiRaw, UriKind.Absolute, out var absolute))
        {
            resolved = absolute;
        }
        else
        {
            try
            {
                resolved = new Uri(feedUri, msiRaw);
            }
            catch (UriFormatException)
            {
                resolved = null;
            }
        }

        if (resolved is null
            || !resolved.IsAbsoluteUri
            || (resolved.Scheme != Uri.UriSchemeHttp && resolved.Scheme != Uri.UriSchemeHttps)
            || string.IsNullOrEmpty(resolved.Host))
        {
            return false;
        }

        msiUri = resolved;
        return true;
    }

    private static bool TryGetString(JsonElement root, string name, out string value)
    {
        value = "";
        if (!root.TryGetProperty(name, out var element) || element.ValueKind != JsonValueKind.String)
        {
            return false;
        }

        value = (element.GetString() ?? "").Trim();
        return true;
    }

    private static string ReadDefaultFeedUrl()
    {
        try
        {
            var value = typeof(UpdateService).Assembly
                .GetCustomAttributes<AssemblyMetadataAttribute>()
                .FirstOrDefault(a => string.Equals(a.Key, MetadataKey, StringComparison.OrdinalIgnoreCase))
                ?.Value?.Trim() ?? "";
            if (value.Length == 0)
            {
                return "";
            }

            if (TryValidateFeedUrl(value, out _))
            {
                return value;
            }

            AppLogger.Instance.Warn("AssemblyMetadata UpdateFeedUrl is ignored: only absolute http/https URLs are allowed");
            return "";
        }
        catch
        {
            return "";
        }
    }

    private static Version DetectCurrentVersion()
    {
        var assembly = typeof(UpdateService).Assembly;
        var text = "";
        try
        {
            var exe = Environment.ProcessPath;
            if (!string.IsNullOrWhiteSpace(exe))
            {
                text = FileVersionInfo.GetVersionInfo(exe).ProductVersion ?? "";
            }
        }
        catch
        {
            // Fall back to the assembly attributes below.
        }

        if (string.IsNullOrWhiteSpace(text))
        {
            text = assembly.GetCustomAttribute<AssemblyInformationalVersionAttribute>()?.InformationalVersion ?? "";
        }

        if (TryParseLooseVersion(text, out var parsed))
        {
            return parsed;
        }

        return assembly.GetName().Version is { } fallback
            ? NormalizeVersion(fallback)
            : new Version(1, 0, 0, 0);
    }

    /// <summary>Parses "1.2.2", "1.2.2.0", "1.2.2+abc123", "1.2.2-beta.1" into a comparable 4-part version.</summary>
    private static bool TryParseLooseVersion(string? text, out Version version)
    {
        version = new Version(0, 0, 0, 0);
        if (string.IsNullOrWhiteSpace(text))
        {
            return false;
        }

        var s = text.Trim();
        var cut = s.IndexOfAny(['+', '-', ' ']);
        if (cut >= 0)
        {
            s = s[..cut];
        }

        if (s.StartsWith("v", StringComparison.OrdinalIgnoreCase))
        {
            s = s[1..];
        }

        if (!Version.TryParse(s, out var parsed) || parsed.Major < 0 || parsed.Minor < 0)
        {
            return false;
        }

        version = NormalizeVersion(parsed);
        return true;
    }

    private static Version NormalizeVersion(Version v) =>
        new(v.Major, v.Minor, Math.Max(v.Build, 0), Math.Max(v.Revision, 0));

    private static string FormatVersion(Version v) => v.Revision > 0 ? v.ToString(4) : v.ToString(3);

    private static string BuildPrompt(UpdateFeedInfo feed)
    {
        var sizePart = feed.Size is long size
            ? $" Размер: {(size / 1048576.0).ToString("0.#", CultureInfo.CurrentCulture)} МБ."
            : "";
        var text = $"Доступно обновление {feed.VersionName} (текущая {CurrentVersionText}).{sizePart} Скачать и установить?";
        if (!string.IsNullOrWhiteSpace(feed.Notes))
        {
            text += "\n\n" + feed.Notes;
        }

        return text;
    }

    private static HttpClient CreateClient(TimeSpan timeout)
    {
        var handler = new SocketsHttpHandler
        {
            AllowAutoRedirect = true,
            MaxAutomaticRedirections = 5,
            ConnectTimeout = TimeSpan.FromSeconds(10),
            AutomaticDecompression = DecompressionMethods.GZip | DecompressionMethods.Deflate,
            UseCookies = false
        };
        var client = new HttpClient(handler, disposeHandler: true)
        {
            Timeout = timeout
        };
        client.DefaultRequestHeaders.UserAgent.ParseAdd($"YtUnblock/{CurrentVersionText}");
        return client;
    }

    private async Task<UpdateFeedInfo> FetchFeedAsync(Uri feedUri, CancellationToken ct)
    {
        using var client = CreateClient(FeedTimeout);
        HttpResponseMessage response;
        try
        {
            using var request = new HttpRequestMessage(HttpMethod.Get, feedUri);
            request.Headers.Accept.ParseAdd("application/json");
            response = await client.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, ct);
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested)
        {
            throw new UpdateException("сервер не ответил вовремя.");
        }
        catch (HttpRequestException ex)
        {
            throw new UpdateException($"ошибка сети ({ex.Message}).");
        }

        using (response)
        {
            if (!response.IsSuccessStatusCode)
            {
                throw new UpdateException($"сервер вернул ошибку {(int)response.StatusCode} ({response.ReasonPhrase}).");
            }

            if (response.Content.Headers.ContentLength is long declared && declared > MaxFeedBytes)
            {
                throw new UpdateException("файл обновлений слишком большой.");
            }

            string json;
            try
            {
                await using var stream = await response.Content.ReadAsStreamAsync(ct);
                using var buffer = new MemoryStream();
                var chunk = new byte[8192];
                var total = 0;
                while (true)
                {
                    var read = await stream.ReadAsync(chunk, ct);
                    if (read == 0)
                    {
                        break;
                    }

                    total += read;
                    if (total > MaxFeedBytes)
                    {
                        throw new UpdateException("файл обновлений слишком большой.");
                    }

                    buffer.Write(chunk, 0, read);
                }

                json = Encoding.UTF8.GetString(buffer.GetBuffer(), 0, (int)buffer.Length);
            }
            catch (OperationCanceledException) when (!ct.IsCancellationRequested)
            {
                throw new UpdateException("сервер не ответил вовремя.");
            }
            catch (HttpRequestException ex)
            {
                throw new UpdateException($"ошибка сети ({ex.Message}).");
            }
            catch (IOException ex)
            {
                throw new UpdateException($"ошибка чтения ответа ({ex.Message}).");
            }

            if (!TryParseFeed(json, feedUri, out var feed, out var error) || feed is null)
            {
                _log.Warn($"Update feed rejected: {error}");
                throw new UpdateException(error);
            }

            return feed;
        }
    }

    private async Task<string> DownloadAndVerifyAsync(UpdateFeedInfo feed, Action<string>? onStatus, CancellationToken ct)
    {
        var updatesDir = Path.Combine(Path.GetTempPath(), "YtUnblock", "updates");
        // VersionName is validated as digits and dots only, so it is safe in a file name.
        var msiPath = Path.Combine(updatesDir, $"YtUnblock-Setup-{feed.VersionName}.msi");
        var partPath = msiPath + ".part";

        try
        {
            Directory.CreateDirectory(updatesDir);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            throw new UpdateException("не удалось создать папку для загрузки обновления.");
        }

        try
        {
            await Task.Run(() => DownloadToPartAsync(feed, partPath, onStatus, ct), ct);

            Report(onStatus, "Проверяем контрольную сумму…");
            string actual;
            try
            {
                await using var stream = new FileStream(
                    partPath,
                    FileMode.Open,
                    FileAccess.Read,
                    FileShare.Read,
                    1024 * 1024,
                    FileOptions.Asynchronous | FileOptions.SequentialScan);
                var hash = await SHA256.HashDataAsync(stream, ct);
                actual = Convert.ToHexStringLower(hash);
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                throw new UpdateException("не удалось прочитать скачанный файл.");
            }

            if (!string.Equals(actual, feed.Sha256, StringComparison.OrdinalIgnoreCase))
            {
                _log.Warn("Update package rejected: SHA-256 mismatch");
                TryDelete(partPath);
                throw new UpdateException("файл обновления повреждён: контрольная сумма SHA-256 не совпадает.");
            }

            try
            {
                File.Move(partPath, msiPath, overwrite: true);
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                throw new UpdateException("не удалось сохранить установщик обновления (возможно, файл занят).");
            }

            _log.Info($"Update package verified ({new FileInfo(msiPath).Length} bytes)");
            return msiPath;
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            TryDelete(partPath);
            throw;
        }
        catch (UpdateException)
        {
            TryDelete(partPath);
            throw;
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or HttpRequestException)
        {
            TryDelete(partPath);
            throw new UpdateException(DescribeException(ex));
        }
    }

    private async Task DownloadToPartAsync(UpdateFeedInfo feed, string partPath, Action<string>? onStatus, CancellationToken ct)
    {
        using var stallCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        using var client = CreateClient(Timeout.InfiniteTimeSpan);

        stallCts.CancelAfter(ReadStallTimeout);
        HttpResponseMessage response;
        try
        {
            using var request = new HttpRequestMessage(HttpMethod.Get, feed.MsiUri);
            response = await client.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, stallCts.Token);
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested)
        {
            throw new UpdateException("сервер не ответил вовремя.");
        }
        catch (HttpRequestException ex)
        {
            throw new UpdateException($"ошибка сети ({ex.Message}).");
        }

        using (response)
        {
            if (response.StatusCode != HttpStatusCode.OK)
            {
                throw new UpdateException($"сервер вернул ошибку {(int)response.StatusCode} ({response.ReasonPhrase}).");
            }

            var declared = response.Content.Headers.ContentLength;
            if (declared is long contentLength)
            {
                if (contentLength > MaxDownloadBytes)
                {
                    throw new UpdateException("размер обновления превышает допустимый предел.");
                }

                if (feed.Size is long expectedLength && contentLength != expectedLength)
                {
                    _log.Warn(
                        $"Update download: Content-Length {contentLength} differs from feed size {expectedLength}; " +
                        "size will be checked after download");
                }
            }

            try
            {
                await using var source = await response.Content.ReadAsStreamAsync(stallCts.Token);
                await using var file = new FileStream(
                    partPath,
                    FileMode.Create,
                    FileAccess.Write,
                    FileShare.None,
                    1024 * 1024,
                    FileOptions.Asynchronous | FileOptions.SequentialScan);
                var buffer = ArrayPool<byte>.Shared.Rent(1024 * 1024);
                try
                {
                    long total = 0;
                    var lastReport = Environment.TickCount64;
                    var totalKnown = feed.Size ?? declared;
                    while (true)
                    {
                        stallCts.CancelAfter(ReadStallTimeout);
                        var read = await source.ReadAsync(buffer.AsMemory(0, buffer.Length), stallCts.Token);
                        if (read == 0)
                        {
                            break;
                        }

                        total += read;
                        if (total > MaxDownloadBytes)
                        {
                            throw new UpdateException("размер обновления превышает допустимый предел.");
                        }

                        if (feed.Size is long expectedSize && total > expectedSize)
                        {
                            throw new UpdateException("размер скачиваемого файла больше, чем указано в фиде.");
                        }

                        await file.WriteAsync(buffer.AsMemory(0, read), ct);

                        var now = Environment.TickCount64;
                        if (now - lastReport >= (long)ProgressInterval.TotalMilliseconds)
                        {
                            lastReport = now;
                            Report(onStatus, FormatProgress(total, totalKnown));
                        }
                    }

                    await file.FlushAsync(ct);
                    if (total == 0)
                    {
                        throw new UpdateException("сервер вернул пустой файл.");
                    }

                    if (feed.Size is long requiredSize && total != requiredSize)
                    {
                        throw new UpdateException(
                            $"размер скачанного файла ({total} байт) не совпадает с указанным в фиде ({requiredSize} байт).");
                    }

                    Report(onStatus, FormatProgress(total, totalKnown));
                }
                finally
                {
                    ArrayPool<byte>.Shared.Return(buffer);
                }
            }
            catch (OperationCanceledException) when (!ct.IsCancellationRequested)
            {
                throw new UpdateException("сервер перестал передавать данные.");
            }
            catch (HttpRequestException ex)
            {
                throw new UpdateException($"ошибка сети ({ex.Message}).");
            }
        }
    }

    private static string FormatProgress(long received, long? total)
    {
        if (total is long length && length > 0)
        {
            var percent = (int)Math.Clamp(received * 100L / length, 0, 100);
            return $"Скачивание обновления… {percent}%";
        }

        var megabytes = received / 1048576.0;
        return $"Скачивание обновления… {megabytes.ToString("0.#", CultureInfo.CurrentCulture)} МБ";
    }

    /// <summary>Returns false only when the user declined the UAC prompt; other failures throw.</summary>
    private bool LaunchInstaller(string msiPath)
    {
        var psi = new ProcessStartInfo
        {
            FileName = "msiexec.exe",
            Arguments = $"/i \"{msiPath}\" /passive /norestart",
            UseShellExecute = true,
            Verb = "runas"
        };

        try
        {
            using var process = Process.Start(psi);
            if (process is null)
            {
                throw new UpdateException("не удалось запустить msiexec.exe.");
            }

            _log.Info($"Update installer started (pid {process.Id}): {Path.GetFileName(msiPath)}");
            return true;
        }
        catch (Win32Exception ex) when (ex.NativeErrorCode == 1223)
        {
            return false;
        }
        catch (Win32Exception ex)
        {
            throw new UpdateException($"не удалось запустить msiexec.exe ({ex.Message}).");
        }
        catch (InvalidOperationException ex)
        {
            throw new UpdateException($"не удалось запустить msiexec.exe ({ex.Message}).");
        }
    }

    private UpdateResult Fail(Window? owner, Action<string>? onStatus, UpdatePhase phase, string detail)
    {
        var (prefix, status) = phase switch
        {
            UpdatePhase.Download => ("Не удалось скачать обновление", "Не удалось скачать обновление"),
            UpdatePhase.Install => ("Не удалось запустить установщик обновления", "Не удалось запустить установщик"),
            _ => ("Не удалось проверить обновления", "Не удалось проверить обновления")
        };
        var message = $"{prefix}: {detail}";
        _log.Warn($"Update {phase.ToString().ToLowerInvariant()} failed: {detail}");
        Report(onStatus, status);
        ShowMessage(owner, message, MessageBoxButton.OK, MessageBoxImage.Warning, MessageBoxResult.OK);
        return new UpdateResult(UpdateOutcome.Failed, message);
    }

    private static void Report(Action<string>? onStatus, string text)
    {
        if (onStatus is null)
        {
            return;
        }

        try
        {
            onStatus(text);
        }
        catch
        {
            // Status delivery must never break the update flow.
        }
    }

    private static string DescribeException(Exception ex) => ex switch
    {
        TaskCanceledException or OperationCanceledException => "сервер не ответил вовремя.",
        HttpRequestException http => $"ошибка сети ({http.Message}).",
        IOException io => $"ошибка записи файла ({io.Message}).",
        UnauthorizedAccessException => "нет доступа к папке загрузок.",
        _ => $"{ex.GetType().Name}: {ex.Message}"
    };

    private static MessageBoxResult ShowMessage(
        Window? owner,
        string text,
        MessageBoxButton buttons,
        MessageBoxImage icon,
        MessageBoxResult defaultResult)
    {
        MessageBoxResult Show()
        {
            try
            {
                if (owner is not null && new WindowInteropHelper(owner).Handle != IntPtr.Zero)
                {
                    return MessageBox.Show(owner, text, WindowTitle, buttons, icon, defaultResult);
                }
            }
            catch (Exception ex) when (ex is InvalidOperationException or Win32Exception)
            {
                // Fall back to an unowned message box below.
            }

            return MessageBox.Show(text, WindowTitle, buttons, icon, defaultResult);
        }

        if (owner is null)
        {
            return MessageBox.Show(text, WindowTitle, buttons, icon, defaultResult);
        }

        try
        {
            return owner.Dispatcher.CheckAccess() ? Show() : owner.Dispatcher.Invoke(Show);
        }
        catch (Exception ex) when (ex is InvalidOperationException or Win32Exception or TaskCanceledException)
        {
            return MessageBox.Show(text, WindowTitle, buttons, icon, defaultResult);
        }
    }

    private static void TryDelete(string path)
    {
        try
        {
            if (File.Exists(path))
            {
                File.Delete(path);
            }
        }
        catch
        {
            // Best effort cleanup of a partial download.
        }
    }

    private static string Shorten(string value, int max) =>
        value.Length <= max ? value : value[..max] + "…";

    private enum UpdatePhase
    {
        Check,
        Download,
        Install
    }

    private sealed class UpdateException : Exception
    {
        public UpdateException(string message) : base(message)
        {
        }
    }
}
