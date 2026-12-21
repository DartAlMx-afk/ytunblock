namespace YtUnblock.Service;

/// <summary>
/// Validates a winws argument template received from the app over IPC (BUG-02).
/// The service runs as SYSTEM and starts a packet filter, so a malformed template is not
/// just a bug: <c>--wf-raw=outbound and tcp ...</c> without quotes turns into a filter for
/// all outbound traffic. Rules:
/// <list type="bullet">
/// <item>double quotes must be balanced;</item>
/// <item><c>--wf-raw</c> must be quoted or point at an <c>@file</c> inside the service root;</item>
/// <item>every <c>--option</c> must start with a whitelisted prefix;</item>
/// <item>absolute paths may only point inside the configured bundle or %ProgramData%\YtUnblock.</item>
/// </list>
/// </summary>
public static class StrategyArgumentValidator
{
    /// <summary>Options winws may receive from the app. Anything else is rejected.</summary>
    private static readonly string[] AllowedOptionPrefixes =
    [
        "--wf-",
        "--filter-",
        "--hostlist",
        "--ipset",
        "--ip-id",
        "--dpi-desync",
        "--dpi-",
        "--wssize",
        "--debug"
    ];

    private const string WfRawOption = "--wf-raw";

    /// <summary>
    /// Throws <see cref="InvalidOperationException"/> with a user-facing Russian message when
    /// the template is not acceptable. <paramref name="trustedRoots"/> are directories and
    /// files the service already trusts (bundle bin, hostlist, %ProgramData%\YtUnblock).
    /// </summary>
    public static void Validate(string commandLine, IReadOnlyList<string> trustedRoots)
    {
        if (string.IsNullOrWhiteSpace(commandLine))
        {
            throw new InvalidOperationException("Аргументы стратегии пусты.");
        }

        EnsureBalancedQuotes(commandLine);
        EnsureWfRawIsSafe(commandLine, trustedRoots);

        var tokens = ArgumentTokenizer.Split(commandLine);
        if (tokens.Count == 0)
        {
            throw new InvalidOperationException("Аргументы стратегии пусты.");
        }

        foreach (var token in tokens)
        {
            ValidateToken(token, trustedRoots);
        }
    }

    private static void EnsureBalancedQuotes(string commandLine)
    {
        var inQuotes = false;

        for (var i = 0; i < commandLine.Length; i++)
        {
            var c = commandLine[i];

            if (c == '\\')
            {
                // The tokenizer treats \" as a literal quote, so skip the escaped character.
                if (i + 1 < commandLine.Length && commandLine[i + 1] == '"')
                {
                    i++;
                }

                continue;
            }

            if (c == '"')
            {
                inQuotes = !inQuotes;
            }
        }

        if (inQuotes)
        {
            throw new InvalidOperationException(
                "Аргументы отклонены: непарная двойная кавычка. Значение с пробелами должно быть " +
                "заключено в кавычки целиком.");
        }
    }

    private static void EnsureWfRawIsSafe(string commandLine, IReadOnlyList<string> trustedRoots)
    {
        var searchFrom = 0;

        while (searchFrom < commandLine.Length)
        {
            var index = commandLine.IndexOf(WfRawOption, searchFrom, StringComparison.OrdinalIgnoreCase);
            if (index < 0)
            {
                return;
            }

            searchFrom = index + WfRawOption.Length;

            // The app quotes the whole token: "--wf-raw=outbound and tcp ...".
            // Quote balance was already checked, and the tokenizer keeps it as a single
            // token, so the filter cannot leak into separate arguments.
            var beforeIndex = index - 1;
            while (beforeIndex >= 0 && char.IsWhiteSpace(commandLine[beforeIndex]))
            {
                beforeIndex--;
            }

            if (beforeIndex >= 0 && commandLine[beforeIndex] == '"')
            {
                continue;
            }

            // --wf-raw-... belongs to a different option; the name must be followed by '=',
            // whitespace or the end of the line.
            if (searchFrom < commandLine.Length
                && !char.IsWhiteSpace(commandLine[searchFrom])
                && commandLine[searchFrom] != '=')
            {
                continue;
            }

            var i = searchFrom;
            while (i < commandLine.Length && char.IsWhiteSpace(commandLine[i]))
            {
                i++;
            }

            if (i < commandLine.Length && commandLine[i] == '=')
            {
                i++;
                while (i < commandLine.Length && char.IsWhiteSpace(commandLine[i]))
                {
                    i++;
                }
            }

            if (i >= commandLine.Length)
            {
                throw new InvalidOperationException(
                    "Аргументы отклонены: у --wf-raw нет значения (ожидается фильтр в кавычках).");
            }

            if (commandLine[i] == '"')
            {
                // Quoted value: the quote balance was checked above, the filter stays one token.
                continue;
            }

            if (commandLine[i] == '@')
            {
                var start = i + 1;
                var end = start;
                while (end < commandLine.Length && !char.IsWhiteSpace(commandLine[end]) && commandLine[end] != '"')
                {
                    end++;
                }

                var file = commandLine[start..end].Trim();
                if (string.IsNullOrWhiteSpace(file) || !IsInsideTrustedRoots(file, trustedRoots))
                {
                    throw new InvalidOperationException(
                        "Аргументы отклонены: --wf-raw может ссылаться на @файл только внутри " +
                        $"{ServicePaths.Root}.");
                }

                continue;
            }

            throw new InvalidOperationException(
                "Аргументы отклонены: --wf-raw должен быть в кавычках (например " +
                "--wf-raw=\"outbound and tcp and tcp.SrcPort >= 40000\") или указывать @файл внутри " +
                $"{ServicePaths.Root}.");
        }
    }

    private static void ValidateToken(string token, IReadOnlyList<string> trustedRoots)
    {
        if (token.StartsWith("--", StringComparison.Ordinal))
        {
            if (!AllowedOptionPrefixes.Any(prefix =>
                    token.StartsWith(prefix, StringComparison.OrdinalIgnoreCase)))
            {
                var name = token.Split('=', 2)[0];
                throw new InvalidOperationException(
                    $"Аргументы отклонены: параметр {name} не разрешён службой. " +
                    "Разрешены только фильтры (--wf-*, --filter-*), --hostlist, --ipset, --ip-id, " +
                    "--dpi-desync*, --wssize и --debug.");
            }
        }

        foreach (var value in EnumeratePathCandidates(token))
        {
            if (value.Contains("..", StringComparison.Ordinal))
            {
                throw new InvalidOperationException(
                    $"Аргументы отклонены: путь «{value}» содержит переход на уровень выше (..). " +
                    "Укажите файл внутри разрешённой папки.");
            }

            if (!LooksLikePath(value))
            {
                continue;
            }

            if (!IsInsideTrustedRoots(value, trustedRoots))
            {
                throw new InvalidOperationException(
                    $"Аргументы отклонены: путь «{value}» вне разрешённой папки {ServicePaths.Root}.");
            }
        }
    }

    /// <summary>Yields the token itself and every value after '=' or '@'.</summary>
    private static IEnumerable<string> EnumeratePathCandidates(string token)
    {
        yield return token;

        var current = token;
        while (true)
        {
            var equals = current.IndexOf('=');
            var at = current.IndexOf('@');
            var cut = equals >= 0 && at >= 0 ? Math.Min(equals, at) : Math.Max(equals, at);
            if (cut < 0 || cut + 1 >= current.Length)
            {
                yield break;
            }

            current = current[(cut + 1)..];
            yield return current;
        }
    }

    private static bool LooksLikePath(string value)
    {
        value = value.Trim().Trim('"');
        if (value.Length == 0)
        {
            return false;
        }

        // Fully qualified ("C:\..." or "\\server\share") or rooted ("\folder").
        return (value.Length >= 2 && char.IsAsciiLetter(value[0]) && value[1] == ':')
            || value.StartsWith(@"\\", StringComparison.Ordinal)
            || value.StartsWith('\\');
    }

    private static bool IsInsideTrustedRoots(string value, IReadOnlyList<string> trustedRoots)
    {
        var path = value.Trim().Trim('"');
        if (path.Length == 0)
        {
            return false;
        }

        string full;
        try
        {
            full = Path.GetFullPath(path);
        }
        catch (Exception)
        {
            return false;
        }

        foreach (var root in trustedRoots)
        {
            if (string.IsNullOrWhiteSpace(root))
            {
                continue;
            }

            string rootFull;
            try
            {
                rootFull = Path.GetFullPath(root);
            }
            catch (Exception)
            {
                continue;
            }

            // Accept the root itself and anything below it. The trailing separator stops
            // "C:\ProgramData\YtUnblockEvil" from matching "C:\ProgramData\YtUnblock".
            var prefix = rootFull.TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar);
            if (full.Equals(prefix, StringComparison.OrdinalIgnoreCase)
                || full.StartsWith(prefix + Path.DirectorySeparatorChar, StringComparison.OrdinalIgnoreCase))
            {
                return true;
            }
        }

        return false;
    }
}
