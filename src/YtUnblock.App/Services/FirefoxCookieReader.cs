using System.Runtime.InteropServices;

namespace YtUnblock.App.Services;

public sealed record FirefoxProfile(string Name, string CookiesPath, DateTime LastWrite);

public sealed record FirefoxCookie(
    string Host,
    string Name,
    string Value,
    string Path,
    long ExpiryUnix,
    bool IsSecure,
    bool IsHttpOnly)
{
    /// <summary>Unix seconds from moz_cookies.lastAccessed (0 when unavailable).</summary>
    public long LastAccessUnix { get; init; }
}

/// <summary>
/// Read-only access to Firefox's cookies.sqlite through the Windows-bundled
/// winsqlite3.dll. The live database is never opened: the importer copies it to a
/// temp folder first, because Firefox keeps it locked while running.
/// Cookie values never reach the log.
/// </summary>
public static class FirefoxCookieReader
{
    private static readonly string[] AllowedDomains =
    [
        "youtube.com",
        "google.com",
        "googleapis.com",
        "gstatic.com"
    ];

    public static string ProfilesRoot => System.IO.Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData),
        "Mozilla",
        "Firefox",
        "Profiles");

    /// <summary>All Firefox profiles that contain a cookie database, newest first.</summary>
    public static IReadOnlyList<FirefoxProfile> FindProfiles()
    {
        var result = new List<FirefoxProfile>();
        try
        {
            if (!Directory.Exists(ProfilesRoot))
            {
                return result;
            }

            foreach (var directory in Directory.GetDirectories(ProfilesRoot))
            {
                var cookies = System.IO.Path.Combine(directory, "cookies.sqlite");
                if (File.Exists(cookies))
                {
                    result.Add(new FirefoxProfile(
                        System.IO.Path.GetFileName(directory),
                        cookies,
                        File.GetLastWriteTimeUtc(cookies)));
                }
            }
        }
        catch
        {
            // A missing or unreadable Firefox profile is not an error.
        }

        return result.OrderByDescending(p => p.LastWrite).ToList();
    }

    /// <summary>Parses a cookies.sqlite copy and keeps only YouTube/Google domains.</summary>
    public static IReadOnlyList<FirefoxCookie> Read(string databasePath, AppLogger? log = null)
    {
        var result = new List<FirefoxCookie>();
        var db = IntPtr.Zero;
        var statement = IntPtr.Zero;

        try
        {
            if (sqlite3_open_v2(databasePath, out db, SqliteOpenReadOnly, IntPtr.Zero) != 0)
            {
                log?.Warn($"Firefox cookies: cannot open database ({Error(db)})");
                return result;
            }

            const string sqlWithAccess =
                "SELECT host, name, value, path, expiry, isSecure, isHttpOnly, lastAccessed FROM moz_cookies";
            const string sqlLegacy =
                "SELECT host, name, value, path, expiry, isSecure, isHttpOnly FROM moz_cookies";

            var hasLastAccess = sqlite3_prepare_v2(db, sqlWithAccess, -1, out statement, IntPtr.Zero) == 0;
            if (!hasLastAccess)
            {
                if (statement != IntPtr.Zero)
                {
                    sqlite3_finalize(statement);
                    statement = IntPtr.Zero;
                }

                if (sqlite3_prepare_v2(db, sqlLegacy, -1, out statement, IntPtr.Zero) != 0)
                {
                    log?.Warn($"Firefox cookies: query failed ({Error(db)})");
                    return result;
                }
            }

            var now = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
            while (sqlite3_step(statement) == SqliteRow)
            {
                var host = ColumnText(statement, 0);
                var name = ColumnText(statement, 1);
                var value = ColumnText(statement, 2);
                var path = ColumnText(statement, 3);
                var expiry = sqlite3_column_int64(statement, 4);
                var secure = sqlite3_column_int(statement, 5) != 0;
                var httpOnly = sqlite3_column_int(statement, 6) != 0;
                var lastAccess = hasLastAccess ? sqlite3_column_int64(statement, 7) : 0;

                if (string.IsNullOrWhiteSpace(host)
                    || string.IsNullOrWhiteSpace(name)
                    || !IsAllowedHost(host)
                    || (expiry > 0 && expiry < now - 60))
                {
                    continue;
                }

                result.Add(new FirefoxCookie(
                    host,
                    name,
                    value ?? "",
                    string.IsNullOrWhiteSpace(path) ? "/" : path,
                    expiry,
                    secure,
                    httpOnly)
                {
                    LastAccessUnix = NormalizeTimestamp(lastAccess)
                });
            }
        }
        catch (Exception ex)
        {
            log?.Warn($"Firefox cookies: {ex.GetType().Name}: {ex.Message}");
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

    public static bool IsAllowedHost(string host)
    {
        var normalized = host.Trim().TrimStart('.').ToLowerInvariant();
        if (normalized.Length == 0)
        {
            return false;
        }

        foreach (var domain in AllowedDomains)
        {
            if (normalized.Equals(domain, StringComparison.Ordinal)
                || normalized.EndsWith("." + domain, StringComparison.Ordinal))
            {
                return true;
            }
        }

        return false;
    }

    /// <summary>lastAccessed is Unix milliseconds in modern Firefox and seconds in older builds.</summary>
    private static long NormalizeTimestamp(long value)
    {
        if (value <= 0)
        {
            return 0;
        }

        return value > 10_000_000_000L ? value / 1000 : value;
    }

    private static string? ColumnText(IntPtr statement, int index)
    {
        var pointer = sqlite3_column_text(statement, index);
        return pointer == IntPtr.Zero ? null : Marshal.PtrToStringUTF8(pointer);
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

    private const int SqliteOpenReadOnly = 1;
    private const int SqliteRow = 100;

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
