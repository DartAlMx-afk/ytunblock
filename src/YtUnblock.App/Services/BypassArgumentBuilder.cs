using System.Text;
using YtUnblock.App.Models;

namespace YtUnblock.App.Services;

/// <summary>
/// Single source of truth for the proxy's outbound local port range.
/// The proxy binds only these ports and winws filters exactly the same range.
/// </summary>
public static class BypassPorts
{
    public const int Min = 40000;
    public const int Max = 40099;

    public static string RawFilter => $"outbound and tcp and tcp.SrcPort >= {Min} and tcp.SrcPort <= {Max}";
}

/// <summary>
/// Turns a hostlist-based winws profile into a port-range profile.
/// In "ports" mode the bypass must only see packets that left the local proxy,
/// i.e. TCP from 40000-40099, so every hostlist/port filter from the template is
/// dropped and one --wf-raw filter replaces it. The desync parameters stay as-is.
/// </summary>
public static class BypassArgumentBuilder
{
    public static string PortsRawFilter => BypassPorts.RawFilter;

    public static bool IsPortsMode(string? filter) =>
        string.Equals(filter?.Trim(), AppSettings.BypassFilterPorts, StringComparison.OrdinalIgnoreCase);

    /// <summary>Token-level transform used by the local winws path.</summary>
    public static List<string> ApplyFilter(IReadOnlyList<string> tokens, string? filter)
    {
        if (!IsPortsMode(filter))
        {
            return tokens.ToList();
        }

        var result = new List<string>(tokens.Count + 1) { $"--wf-raw={PortsRawFilter}" };
        foreach (var token in tokens)
        {
            if (IsReplacedFilterToken(token))
            {
                continue;
            }

            result.Add(token);
        }

        return result;
    }

    /// <summary>
    /// String-level transform for the service path: the service tokenizes the argument
    /// template again, so tokens are re-quoted exactly the way ArgumentTokenizer reads them.
    /// </summary>
    public static string ApplyFilterToString(string? commandLine, string? filter)
    {
        if (!IsPortsMode(filter) || string.IsNullOrWhiteSpace(commandLine))
        {
            return commandLine ?? "";
        }

        var tokens = ArgumentTokenizer.Split(commandLine);
        var transformed = ApplyFilter(tokens, filter);
        return string.Join(' ', transformed.Select(Quote));
    }

    private static bool IsReplacedFilterToken(string token) =>
        token.StartsWith("--hostlist", StringComparison.OrdinalIgnoreCase)
        || token.StartsWith("--filter-tcp", StringComparison.OrdinalIgnoreCase)
        || token.StartsWith("--filter-udp", StringComparison.OrdinalIgnoreCase)
        || token.StartsWith("--wf-tcp", StringComparison.OrdinalIgnoreCase)
        || token.StartsWith("--wf-udp", StringComparison.OrdinalIgnoreCase)
        || token.StartsWith("--wf-raw", StringComparison.OrdinalIgnoreCase);

    private static string Quote(string token)
    {
        if (token.Length > 0 && token.IndexOfAny([' ', '\t', '"']) < 0)
        {
            return token;
        }

        var sb = new StringBuilder(token.Length + 2);
        sb.Append('"');
        var backslashes = 0;

        foreach (var c in token)
        {
            if (c == '\\')
            {
                backslashes++;
                continue;
            }

            if (c == '"')
            {
                sb.Append('\\', backslashes * 2 + 1).Append('"');
                backslashes = 0;
                continue;
            }

            sb.Append('\\', backslashes).Append(c);
            backslashes = 0;
        }

        sb.Append('\\', backslashes * 2).Append('"');
        return sb.ToString();
    }
}
