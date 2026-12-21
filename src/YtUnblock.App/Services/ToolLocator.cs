namespace YtUnblock.App.Services;

/// <summary>
/// Finds external tools without relying on the current working directory: the app
/// ships them next to the executable (tools\) and falls back to the repository's
/// tools\ folder while running from bin\Release.
/// </summary>
public static class ToolLocator
{
    public static string? FindYtDlp()
    {
        foreach (var candidate in Candidates("yt-dlp.exe"))
        {
            if (File.Exists(candidate))
            {
                return candidate;
            }
        }

        return null;
    }

    public static string? FindFfmpeg()
    {
        // Prefer the bundled copy over PATH: an old or incompatible ffmpeg on PATH
        // must not shadow the one shipped with the app.
        foreach (var candidate in Candidates("ffmpeg.exe"))
        {
            if (File.Exists(candidate))
            {
                return Path.GetFullPath(candidate);
            }
        }

        return FindOnPath("ffmpeg.exe");
    }

    public static string? FindOnPath(string fileName)
    {
        var path = Environment.GetEnvironmentVariable("PATH") ?? "";
        foreach (var directory in path.Split(Path.PathSeparator, StringSplitOptions.RemoveEmptyEntries))
        {
            try
            {
                var candidate = Path.Combine(directory.Trim(), fileName);
                if (File.Exists(candidate))
                {
                    return Path.GetFullPath(candidate);
                }
            }
            catch
            {
                // A malformed PATH entry must not break the search.
            }
        }

        return null;
    }

    private static IEnumerable<string> Candidates(string fileName)
    {
        var baseDir = AppContext.BaseDirectory;
        var candidates = new List<string>
        {
            Path.Combine(baseDir, fileName),
            Path.Combine(baseDir, "tools", fileName)
        };

        try
        {
            var directory = new DirectoryInfo(baseDir);
            for (var i = 0; i < 6 && directory is not null; i++)
            {
                candidates.Add(Path.Combine(directory.FullName, "tools", fileName));
                directory = directory.Parent;
            }
        }
        catch
        {
            // ignore inaccessible parents
        }

        candidates.Add(Path.Combine(Environment.CurrentDirectory, "tools", fileName));
        return candidates;
    }
}
