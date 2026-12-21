using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;

namespace YtUnblock.App.Services;

/// <summary>A Chromium cookie database (and the Local State next to it) of one profile.</summary>
public sealed record ChromiumProfile(string Name, string CookiesPath, string LocalStatePath, DateTime LastWrite);

/// <summary>Cookies and counters produced from one browser's profile databases.</summary>
public sealed record ChromiumReadResult(
    IReadOnlyList<ImportedCookie> Cookies,
    int Total,
    int Skipped,
    int Undecrypted,
    int AppBoundBlocked,
    IReadOnlyList<string> Profiles);

/// <summary>
/// Read-only (private copy) access to Chromium-family cookie databases on Windows:
/// Chrome, Edge, Brave, Opera, Yandex, Vivaldi and Chromium.
/// Decryption uses the browser's own Local State key (DPAPI CurrentUser + AES-256-GCM)
/// with the legacy AES-128-CBC fallback. App-Bound Encryption (v20) is attempted with
/// the current user's DPAPI key only; it is never bypassed or elevated. Values never
/// reach the log.
/// </summary>
public static class ChromiumCookieReader
{
    private const long ChromiumEpochOffsetMicros = 11644473600000000L;
    private const int SqliteOpenReadWrite = 2;
    private const int SqliteRow = 100;

    private static readonly byte[] PeanutsKey = Rfc2898DeriveBytes.Pbkdf2(
        Encoding.ASCII.GetBytes("peanuts"),
        Encoding.ASCII.GetBytes("saltysalt"),
        1,
        HashAlgorithmName.SHA1,
        16);

    private static readonly byte[] LegacyIv = Enumerable.Repeat((byte)' ', 16).ToArray();
    private static readonly UTF8Encoding StrictUtf8 = new(false, true);

    private sealed record RootSpec(string Path, bool DirectProfile);

    private readonly record struct LocalStateKeys(byte[]? MasterKey, byte[]? AppBoundKey);

    private enum DecryptStatus
    {
        Ok,
        Failed,
        AppBound
    }

    private sealed class ReadStats
    {
        public int Total;
        public int Skipped;
        public int Undecrypted;
        public int AppBoundBlocked;
    }

    /// <summary>
    /// Finds cookie databases of a Chromium-family browser. The optional override
    /// replaces the standard "User Data" root (used by tests).
    /// </summary>
    public static IReadOnlyList<ChromiumProfile> FindProfiles(BrowserKind kind, string? userDataRootOverride = null)
    {
        var result = new List<ChromiumProfile>();
        try
        {
            var roots = userDataRootOverride is not null
                ? [new RootSpec(userDataRootOverride, DirectProfile: false)]
                : GetRoots(kind);

            foreach (var root in roots)
            {
                AddRootProfiles(root, result);
            }
        }
        catch
        {
            // A missing or unreadable profile folder is not an error.
        }

        return result
            .OrderByDescending(p => p.LastWrite)
            .ThenBy(p => p.Name, StringComparer.OrdinalIgnoreCase)
            .ToList();
    }

    private static IReadOnlyList<RootSpec> GetRoots(BrowserKind kind)
    {
        var local = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
        var roaming = Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData);

        return kind switch
        {
            BrowserKind.Chrome => [new RootSpec(Path.Combine(local, "Google", "Chrome", "User Data"), false)],
            BrowserKind.Edge => [new RootSpec(Path.Combine(local, "Microsoft", "Edge", "User Data"), false)],
            BrowserKind.Brave => [new RootSpec(Path.Combine(local, "BraveSoftware", "Brave-Browser", "User Data"), false)],
            BrowserKind.Chromium => [new RootSpec(Path.Combine(local, "Chromium", "User Data"), false)],
            BrowserKind.Vivaldi => [new RootSpec(Path.Combine(local, "Vivaldi", "User Data"), false)],
            BrowserKind.Yandex => [new RootSpec(Path.Combine(local, "Yandex", "YandexBrowser", "User Data"), false)],
            BrowserKind.Opera =>
            [
                new RootSpec(Path.Combine(roaming, "Opera Software", "Opera Stable"), true),
                new RootSpec(Path.Combine(roaming, "Opera Software", "Opera GX Stable"), true)
            ],
            _ => Array.Empty<RootSpec>()
        };
    }

    private static void AddRootProfiles(RootSpec root, List<ChromiumProfile> result)
    {
        if (!Directory.Exists(root.Path))
        {
            return;
        }

        if (root.DirectProfile)
        {
            var cookies = FindCookiesFile(root.Path);
            if (cookies is null)
            {
                return;
            }

            var name = Path.GetFileName(root.Path.TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar));
            result.Add(new ChromiumProfile(
                name,
                cookies,
                ResolveLocalState(root.Path, root.Path),
                File.GetLastWriteTimeUtc(cookies)));
            return;
        }

        var rootLocalState = Path.Combine(root.Path, "Local State");
        foreach (var directory in Directory.GetDirectories(root.Path))
        {
            var cookies = FindCookiesFile(directory);
            if (cookies is null)
            {
                continue;
            }

            result.Add(new ChromiumProfile(
                Path.GetFileName(directory),
                cookies,
                ResolveLocalState(root.Path, directory),
                File.GetLastWriteTimeUtc(cookies)));
        }
    }

    private static string ResolveLocalState(string rootPath, string profilePath)
    {
        var rootLocalState = Path.Combine(rootPath, "Local State");
        if (File.Exists(rootLocalState))
        {
            return rootLocalState;
        }

        var profileLocalState = Path.Combine(profilePath, "Local State");
        return File.Exists(profileLocalState) ? profileLocalState : rootLocalState;
    }

    private static string? FindCookiesFile(string profileDirectory)
    {
        var network = Path.Combine(profileDirectory, "Network", "Cookies");
        if (File.Exists(network))
        {
            return network;
        }

        var legacy = Path.Combine(profileDirectory, "Cookies");
        return File.Exists(legacy) ? legacy : null;
    }

    /// <summary>
    /// Reads and decrypts cookies from the given profiles, merges duplicates
    /// (name + host + path) and prefers the freshest last_access_utc/expires_utc.
    /// </summary>
    public static ChromiumReadResult ReadProfiles(
        IReadOnlyList<ChromiumProfile> profiles,
        AppLogger? log = null,
        CancellationToken ct = default)
    {
        var stats = new ReadStats();
        var best = new Dictionary<string, ImportedCookie>(StringComparer.Ordinal);
        var keysCache = new Dictionary<string, LocalStateKeys>(StringComparer.OrdinalIgnoreCase);
        var profileNames = new List<string>();
        var nowUtc = DateTime.UtcNow;

        foreach (var profile in profiles.OrderByDescending(p => p.LastWrite))
        {
            ct.ThrowIfCancellationRequested();
            profileNames.Add(profile.Name);

            if (!keysCache.TryGetValue(profile.LocalStatePath, out var keys))
            {
                keys = LoadKeys(profile.LocalStatePath, log);
                keysCache[profile.LocalStatePath] = keys;
            }

            var tempRoot = Path.Combine(Path.GetTempPath(), "YtUnblock");
            var tempDirectory = Path.Combine(tempRoot, $"browser-{Guid.NewGuid():N}");
            var copyPath = Path.Combine(tempDirectory, "Cookies");
            try
            {
                Directory.CreateDirectory(tempDirectory);
                CopyDatabase(profile.CookiesPath, copyPath);
                var rows = ReadDatabase(copyPath, profile.Name, keys, stats, nowUtc, log, ct);
                foreach (var cookie in rows)
                {
                    ct.ThrowIfCancellationRequested();
                    var key = $"{cookie.Host.ToLowerInvariant()}\n{cookie.Name}\n{cookie.Path}";
                    if (best.TryGetValue(key, out var existing))
                    {
                        stats.Skipped++;
                        if (IsFresher(cookie, existing))
                        {
                            best[key] = cookie;
                        }
                    }
                    else
                    {
                        best[key] = cookie;
                    }
                }
            }
            catch (OperationCanceledException)
            {
                throw;
            }
            catch (Exception ex)
            {
                log?.Warn($"Chromium cookies ({profile.Name}): profile skipped ({ex.GetType().Name})");
            }
            finally
            {
                DeleteTempDirectory(tempDirectory);
            }
        }

        var cookies = best.Values
            .OrderBy(c => c.Host, StringComparer.OrdinalIgnoreCase)
            .ThenBy(c => c.Name, StringComparer.Ordinal)
            .ThenBy(c => c.Path, StringComparer.Ordinal)
            .ToList();

        return new ChromiumReadResult(cookies, stats.Total, stats.Skipped, stats.Undecrypted, stats.AppBoundBlocked, profileNames);
    }

    private static bool IsFresher(ImportedCookie candidate, ImportedCookie existing)
    {
        if (candidate.FreshnessUnix != existing.FreshnessUnix)
        {
            return candidate.FreshnessUnix > existing.FreshnessUnix;
        }

        return candidate.ExpiresUtc > existing.ExpiresUtc;
    }

    private static List<ImportedCookie> ReadDatabase(
        string databasePath,
        string profileName,
        LocalStateKeys keys,
        ReadStats stats,
        DateTime nowUtc,
        AppLogger? log,
        CancellationToken ct)
    {
        var result = new List<ImportedCookie>();
        var db = IntPtr.Zero;
        var statement = IntPtr.Zero;
        try
        {
            if (sqlite3_open_v2(databasePath, out db, SqliteOpenReadWrite, IntPtr.Zero) != 0)
            {
                log?.Warn($"Chromium cookies ({profileName}): cannot open database ({Error(db)})");
                return result;
            }

            const string sql =
                "SELECT host_key, name, value, encrypted_value, path, expires_utc, is_secure, is_httponly, last_access_utc FROM cookies";
            const string fallbackSql =
                "SELECT host_key, name, value, encrypted_value, path, expires_utc, is_secure, is_httponly, 0 FROM cookies";

            var hasLastAccess = sqlite3_prepare_v2(db, sql, -1, out statement, IntPtr.Zero) == 0;
            if (!hasLastAccess)
            {
                if (statement != IntPtr.Zero)
                {
                    sqlite3_finalize(statement);
                    statement = IntPtr.Zero;
                }

                if (sqlite3_prepare_v2(db, fallbackSql, -1, out statement, IntPtr.Zero) != 0)
                {
                    log?.Warn($"Chromium cookies ({profileName}): query failed ({Error(db)})");
                    return result;
                }
            }

            while (sqlite3_step(statement) == SqliteRow)
            {
                ct.ThrowIfCancellationRequested();

                var host = ColumnText(statement, 0)?.Trim() ?? "";
                var name = ColumnText(statement, 1) ?? "";
                if (host.Length == 0 || string.IsNullOrWhiteSpace(name) || !FirefoxCookieReader.IsAllowedHost(host))
                {
                    continue;
                }

                stats.Total++;

                var path = ColumnText(statement, 4);
                if (string.IsNullOrWhiteSpace(path))
                {
                    path = "/";
                }

                var expiresUtc = sqlite3_column_int64(statement, 5);
                var isSecure = sqlite3_column_int(statement, 6) != 0;
                var isHttpOnly = sqlite3_column_int(statement, 7) != 0;
                var lastAccessUtc = sqlite3_column_int64(statement, 8);

                if (!TryConvertExpires(expiresUtc, nowUtc, out var expires, out var expiresUnix))
                {
                    stats.Skipped++;
                    continue;
                }

                var storedValue = ColumnText(statement, 2);
                string value;
                if (!string.IsNullOrEmpty(storedValue))
                {
                    value = storedValue;
                }
                else
                {
                    var encrypted = ColumnBlob(statement, 3);
                    if (encrypted.Length == 0)
                    {
                        stats.Skipped++;
                        continue;
                    }

                    var status = TryDecryptValue(encrypted, host, keys, out value);
                    if (status == DecryptStatus.AppBound)
                    {
                        stats.Undecrypted++;
                        stats.AppBoundBlocked++;
                        continue;
                    }

                    if (status != DecryptStatus.Ok)
                    {
                        stats.Undecrypted++;
                        continue;
                    }
                }

                if (value.Length == 0)
                {
                    stats.Skipped++;
                    continue;
                }

                var lastAccessUnix = ToUnixSeconds(lastAccessUtc);
                var freshness = lastAccessUnix > 0 ? lastAccessUnix : expiresUnix;
                result.Add(new ImportedCookie(host, name, value, path, expires, isSecure, isHttpOnly, freshness));
            }
        }
        catch (OperationCanceledException)
        {
            throw;
        }
        catch (Exception ex)
        {
            log?.Warn($"Chromium cookies ({profileName}): read failed ({ex.GetType().Name})");
        }
        finally
        {
            if (statement != IntPtr.Zero)
            {
                sqlite3_finalize(statement);
            }

            if (db != IntPtr.Zero)
            {
                sqlite3_close_v2(db);
            }
        }

        return result;
    }

    private static bool TryConvertExpires(long expiresUtc, DateTime nowUtc, out DateTime expires, out long expiresUnix)
    {
        expires = default;
        expiresUnix = 0;

        if (expiresUtc <= 0)
        {
            // Session cookie: WebView2 still wants a concrete expiry.
            expires = nowUtc.AddDays(30);
            expiresUnix = new DateTimeOffset(expires).ToUnixTimeSeconds();
            return true;
        }

        var unixMicros = expiresUtc - ChromiumEpochOffsetMicros;
        var nowMicros = (nowUtc.Ticks - DateTime.UnixEpoch.Ticks) / 10;
        if (unixMicros <= nowMicros - 60_000_000L)
        {
            return false;
        }

        const long maxMicros = 253402300799_999_000L; // 9999-12-31T23:59:59.999999Z
        if (unixMicros > maxMicros)
        {
            expires = nowUtc.AddDays(400);
        }
        else
        {
            // Chrome caps persistent cookies at 400 days; anything far beyond that is bogus data.
            expires = DateTimeOffset.FromUnixTimeMilliseconds(unixMicros / 1000).UtcDateTime;
            if (expires > nowUtc.AddYears(5))
            {
                expires = nowUtc.AddDays(400);
            }
        }

        expiresUnix = new DateTimeOffset(expires).ToUnixTimeSeconds();
        return true;
    }

    private static long ToUnixSeconds(long chromiumMicros)
    {
        if (chromiumMicros <= 0)
        {
            return 0;
        }

        var seconds = (chromiumMicros - ChromiumEpochOffsetMicros) / 1_000_000L;
        return seconds > 0 ? seconds : 0;
    }

    private static DecryptStatus TryDecryptValue(byte[] blob, string hostKey, LocalStateKeys keys, out string value)
    {
        value = "";
        if (blob.Length < 3)
        {
            return TryLegacyCbc(blob, hostKey, out value) ? DecryptStatus.Ok : DecryptStatus.Failed;
        }

        var prefix = Encoding.ASCII.GetString(blob, 0, 3);
        var payload = blob[3..];
        switch (prefix)
        {
            case "v10":
            case "v11":
                if (keys.MasterKey is { Length: > 0 } master && TryAesGcm(master, payload, hostKey, out value))
                {
                    return DecryptStatus.Ok;
                }

                if (TryLegacyCbc(payload, hostKey, out value))
                {
                    return DecryptStatus.Ok;
                }

                return DecryptStatus.Failed;

            case "v20":
                if (keys.AppBoundKey is { Length: > 0 } appBound)
                {
                    if (TryAesGcm(appBound, payload, hostKey, out value))
                    {
                        return DecryptStatus.Ok;
                    }

                    // Some builds wrap an additional 32-byte header next to the nonce.
                    if (payload.Length > 32 && TryAesGcm(appBound, payload[32..], hostKey, out value))
                    {
                        return DecryptStatus.Ok;
                    }
                }

                return DecryptStatus.AppBound;

            default:
                if (keys.MasterKey is { Length: > 0 } masterDefault && TryAesGcm(masterDefault, blob, hostKey, out value))
                {
                    return DecryptStatus.Ok;
                }

                if (TryLegacyCbc(blob, hostKey, out value))
                {
                    return DecryptStatus.Ok;
                }

                return DecryptStatus.Failed;
        }
    }

    private static bool TryAesGcm(byte[] key, byte[] payload, string hostKey, out string value)
    {
        value = "";
        if (key.Length is not (16 or 24 or 32) || payload.Length < 12 + 16)
        {
            return false;
        }

        try
        {
            var nonce = payload.AsSpan(0, 12);
            var tag = payload.AsSpan(payload.Length - 16, 16);
            var cipher = payload.AsSpan(12, payload.Length - 12 - 16);
            var plain = new byte[cipher.Length];
            using var aes = new AesGcm(key, 16);
            aes.Decrypt(nonce, cipher, tag, plain);
            return StripHostHashAndDecode(plain, hostKey, out value);
        }
        catch (CryptographicException)
        {
            return false;
        }
        catch (ArgumentException)
        {
            return false;
        }
    }

    private static bool TryLegacyCbc(byte[] payload, string hostKey, out string value)
    {
        value = "";
        if (payload.Length < 16 || payload.Length % 16 != 0)
        {
            return false;
        }

        try
        {
            using var aes = Aes.Create();
            aes.Key = PeanutsKey;
            aes.IV = LegacyIv;
            aes.Mode = CipherMode.CBC;
            aes.Padding = PaddingMode.PKCS7;
            using var decryptor = aes.CreateDecryptor();
            var plain = decryptor.TransformFinalBlock(payload, 0, payload.Length);
            return StripHostHashAndDecode(plain, hostKey, out value);
        }
        catch (CryptographicException)
        {
            return false;
        }
    }

    private static bool StripHostHashAndDecode(byte[] plain, string hostKey, out string value)
    {
        value = "";
        var span = plain.AsSpan();

        if (span.Length >= 32)
        {
            Span<byte> hash = stackalloc byte[32];
            SHA256.HashData(Encoding.UTF8.GetBytes(hostKey), hash);
            if (span[..32].SequenceEqual(hash))
            {
                span = span[32..];
            }
        }

        while (!span.IsEmpty && span[^1] == 0)
        {
            span = span[..^1];
        }

        if (span.IsEmpty)
        {
            return false;
        }

        try
        {
            var text = StrictUtf8.GetString(span);
            if (text.Length == 0)
            {
                return false;
            }

            value = text;
            return true;
        }
        catch (DecoderFallbackException)
        {
            return false;
        }
    }

    private static LocalStateKeys LoadKeys(string? localStatePath, AppLogger? log)
    {
        if (string.IsNullOrEmpty(localStatePath) || !File.Exists(localStatePath))
        {
            return default;
        }

        try
        {
            using var stream = new FileStream(
                localStatePath,
                FileMode.Open,
                FileAccess.Read,
                FileShare.ReadWrite | FileShare.Delete);
            using var document = JsonDocument.Parse(stream);
            if (!document.RootElement.TryGetProperty("os_crypt", out var osCrypt)
                || osCrypt.ValueKind != JsonValueKind.Object)
            {
                return default;
            }

            byte[]? master = null;
            byte[]? appBound = null;

            if (osCrypt.TryGetProperty("encrypted_key", out var encryptedKey)
                && encryptedKey.ValueKind == JsonValueKind.String)
            {
                master = UnwrapDpapiKey(encryptedKey.GetString(), "DPAPI");
            }

            if (osCrypt.TryGetProperty("app_bound_encrypted_key", out var appBoundKey)
                && appBoundKey.ValueKind == JsonValueKind.String)
            {
                // App-Bound Encryption normally needs the SYSTEM-scoped elevation
                // service. We only try the current user's DPAPI layer; failure is
                // reported as "undecrypted", never worked around.
                appBound = UnwrapDpapiKey(appBoundKey.GetString(), "APPB");
            }

            return new LocalStateKeys(master, appBound);
        }
        catch (Exception ex)
        {
            log?.Warn($"Chromium cookies: Local State unreadable ({ex.GetType().Name})");
            return default;
        }
    }

    private static byte[]? UnwrapDpapiKey(string? base64, string prefix)
    {
        if (string.IsNullOrWhiteSpace(base64))
        {
            return null;
        }

        byte[] raw;
        try
        {
            raw = Convert.FromBase64String(base64);
        }
        catch (FormatException)
        {
            return null;
        }

        var prefixBytes = Encoding.ASCII.GetBytes(prefix);
        if (raw.Length > prefixBytes.Length && raw.AsSpan(0, prefixBytes.Length).SequenceEqual(prefixBytes))
        {
            raw = raw[prefixBytes.Length..];
        }

        var key = Dpapi.Unprotect(raw);
        return key is { Length: 16 or 24 or 32 } ? key : null;
    }

    private static void CopyDatabase(string source, string destination)
    {
        using (var input = new FileStream(
                   source,
                   FileMode.Open,
                   FileAccess.Read,
                   FileShare.ReadWrite | FileShare.Delete))
        using (var output = File.Create(destination))
        {
            input.CopyTo(output);
        }

        foreach (var suffix in new[] { "-wal", "-shm" })
        {
            var sidecar = source + suffix;
            if (!File.Exists(sidecar))
            {
                continue;
            }

            try
            {
                using var input = new FileStream(
                    sidecar,
                    FileMode.Open,
                    FileAccess.Read,
                    FileShare.ReadWrite | FileShare.Delete);
                using var output = File.Create(destination + suffix);
                input.CopyTo(output);
            }
            catch
            {
                // Missing WAL/SHM only means slightly older cookies; never a blocker.
            }
        }
    }

    private static void DeleteTempDirectory(string directory)
    {
        for (var attempt = 0; attempt < 3; attempt++)
        {
            try
            {
                if (Directory.Exists(directory))
                {
                    Directory.Delete(directory, recursive: true);
                }

                return;
            }
            catch
            {
                if (attempt < 2)
                {
                    Thread.Sleep(80);
                }
            }
        }
    }

    private static string? ColumnText(IntPtr statement, int index)
    {
        var pointer = sqlite3_column_text(statement, index);
        return pointer == IntPtr.Zero ? null : Marshal.PtrToStringUTF8(pointer);
    }

    private static byte[] ColumnBlob(IntPtr statement, int index)
    {
        var pointer = sqlite3_column_blob(statement, index);
        var length = sqlite3_column_bytes(statement, index);
        if (pointer == IntPtr.Zero || length <= 0)
        {
            return Array.Empty<byte>();
        }

        var buffer = new byte[length];
        Marshal.Copy(pointer, buffer, 0, length);
        return buffer;
    }

    private static string Error(IntPtr db)
    {
        if (db == IntPtr.Zero)
        {
            return "database unavailable";
        }

        var pointer = sqlite3_errmsg(db);
        return pointer == IntPtr.Zero ? "unknown" : Marshal.PtrToStringUTF8(pointer) ?? "unknown";
    }

    private static class Dpapi
    {
        private const int CryptProtectUiForbidden = 0x1;

        [StructLayout(LayoutKind.Sequential)]
        private struct DataBlob
        {
            public int cbData;
            public IntPtr pbData;
        }

        [DllImport("crypt32.dll", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool CryptUnprotectData(
            ref DataBlob pDataIn,
            IntPtr ppszDataDescr,
            IntPtr pOptionalEntropy,
            IntPtr pvReserved,
            IntPtr pPromptStruct,
            int dwFlags,
            out DataBlob pDataOut);

        [DllImport("kernel32.dll")]
        private static extern IntPtr LocalFree(IntPtr hMem);

        public static byte[]? Unprotect(byte[] data)
        {
            var input = new DataBlob();
            var output = new DataBlob();
            try
            {
                if (data.Length == 0)
                {
                    return null;
                }

                input.cbData = data.Length;
                input.pbData = Marshal.AllocHGlobal(data.Length);
                Marshal.Copy(data, 0, input.pbData, data.Length);

                if (!CryptUnprotectData(
                        ref input,
                        IntPtr.Zero,
                        IntPtr.Zero,
                        IntPtr.Zero,
                        IntPtr.Zero,
                        CryptProtectUiForbidden,
                        out output))
                {
                    return null;
                }

                if (output.pbData == IntPtr.Zero || output.cbData <= 0)
                {
                    return null;
                }

                var result = new byte[output.cbData];
                Marshal.Copy(output.pbData, result, 0, output.cbData);
                return result;
            }
            catch
            {
                return null;
            }
            finally
            {
                if (input.pbData != IntPtr.Zero)
                {
                    Marshal.FreeHGlobal(input.pbData);
                }

                if (output.pbData != IntPtr.Zero)
                {
                    LocalFree(output.pbData);
                }
            }
        }
    }

    [DllImport("winsqlite3.dll", CallingConvention = CallingConvention.Cdecl)]
    private static extern int sqlite3_open_v2(
        [MarshalAs(UnmanagedType.LPUTF8Str)] string filename,
        out IntPtr database,
        int flags,
        IntPtr vfs);

    [DllImport("winsqlite3.dll", CallingConvention = CallingConvention.Cdecl)]
    private static extern int sqlite3_prepare_v2(
        IntPtr database,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string sql,
        int bytes,
        out IntPtr statement,
        IntPtr tail);

    [DllImport("winsqlite3.dll", CallingConvention = CallingConvention.Cdecl)]
    private static extern int sqlite3_step(IntPtr statement);

    [DllImport("winsqlite3.dll", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr sqlite3_column_text(IntPtr statement, int index);

    [DllImport("winsqlite3.dll", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr sqlite3_column_blob(IntPtr statement, int index);

    [DllImport("winsqlite3.dll", CallingConvention = CallingConvention.Cdecl)]
    private static extern int sqlite3_column_bytes(IntPtr statement, int index);

    [DllImport("winsqlite3.dll", CallingConvention = CallingConvention.Cdecl)]
    private static extern int sqlite3_column_int(IntPtr statement, int index);

    [DllImport("winsqlite3.dll", CallingConvention = CallingConvention.Cdecl)]
    private static extern long sqlite3_column_int64(IntPtr statement, int index);

    [DllImport("winsqlite3.dll", CallingConvention = CallingConvention.Cdecl)]
    private static extern int sqlite3_finalize(IntPtr statement);

    [DllImport("winsqlite3.dll", CallingConvention = CallingConvention.Cdecl)]
    private static extern int sqlite3_close_v2(IntPtr database);

    [DllImport("winsqlite3.dll", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr sqlite3_errmsg(IntPtr database);
}
