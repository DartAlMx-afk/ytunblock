using System.Collections.Concurrent;
using System.Diagnostics;
using System.Net;
using System.Net.Http;
using System.Net.Http.Headers;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Authentication;
using System.Text.Json;

namespace YtUnblock.App.Services;

public sealed record IpPin(string Host, string Ip, string Source, long TcpConnectMs);

public sealed record IpPinResult(
    string HostResolverRules,
    IReadOnlyList<IpPin> Pins,
    bool UsedDoh,
    string? Warning)
{
    public bool HasPins => Pins.Count > 0;
}

/// <summary>
/// Resolves A records over DoH and pins the first TCP-reachable address per host.
/// The host-resolver-rules string is later handed to Chromium so the browser never touches
/// a blackholed address from the provider's DNS rotation.
/// </summary>
/// <remarks>
/// Several independent DoH providers are tried (Cloudflare, Google, Quad9) because a single
/// provider may answer NXDOMAIN for a name that exists (BUG-51). The system resolver is the
/// last resort only: it may be spoofed by the router, so its answers are recorded as
/// "unverified" and any answer from 198.51.100.0/24 is discarded outright.
/// </remarks>
public class IpPinService
{
    private const int TlsTimeoutMs = 2000;
    private const int DohAttemptTimeoutMs = 3000;
    private const int DohTotalBudgetMs = 12_000;
    private const int UnverifiedMemoryMs = 5 * 60 * 1000;

    private const string DoHCloudflare = "https://1.1.1.1/dns-query";
    private const string DoHCloudflareAlt = "https://1.0.0.1/dns-query";
    private const string DoHGoogle = "https://dns.google/resolve";
    private const string DoHQuad9 = "https://dns.quad9.net:5053/dns-query";

    private static readonly string[] DefaultDohEndpoints =
    [
        DoHCloudflare,
        DoHCloudflareAlt,
        DoHGoogle,
        DoHQuad9
    ];

    private readonly AppLogger _log;
    private readonly HttpClient _http;

    /// <summary>IPs that came from the (possibly spoofed) system resolver, with an expiry.</summary>
    private readonly ConcurrentDictionary<string, long> _unverified = new(StringComparer.OrdinalIgnoreCase);

    public IpPinService(AppLogger log)
    {
        _log = log;
        _http = new HttpClient(new SocketsHttpHandler
        {
            UseProxy = false,
            ConnectTimeout = TimeSpan.FromSeconds(4),
            PooledConnectionLifetime = TimeSpan.FromMinutes(2)
        })
        {
            Timeout = TimeSpan.FromSeconds(6)
        };
        _http.DefaultRequestHeaders.Accept.Add(
            new MediaTypeWithQualityHeaderValue("application/dns-json"));
    }

    /// <summary>DoH providers in order of preference. Overridable for tests.</summary>
    protected virtual IReadOnlyList<string> DohEndpoints => DefaultDohEndpoints;

    /// <summary>
    /// True when <paramref name="ip"/> was returned by the system resolver after every DoH
    /// provider failed, i.e. the address has not been confirmed by an independent resolver.
    /// </summary>
    public bool IsUnverified(string ip)
    {
        if (!_unverified.TryGetValue(ip, out var expiresAt))
        {
            return false;
        }

        if (expiresAt > Environment.TickCount64)
        {
            return true;
        }

        _unverified.TryRemove(ip, out _);
        return false;
    }

    public async Task<IpPinResult> BuildPinsAsync(
        IReadOnlyList<string> hosts,
        IReadOnlyCollection<string> blockedIps,
        bool preferDoh = true,
        CancellationToken ct = default)
    {
        if (hosts.Count == 0)
        {
            return new IpPinResult("", [], false, "host list is empty");
        }

        var blocked = new HashSet<string>(blockedIps, StringComparer.OrdinalIgnoreCase);
        var tasks = hosts.Select(host => ResolveHostAsync(host, blocked, preferDoh, ct));
        var perHost = await Task.WhenAll(tasks).ConfigureAwait(false);

        var pins = perHost.Where(p => p.Pin is not null).Select(p => p.Pin!).ToList();
        var usedDoh = perHost.All(p => p.Source == "DoH");
        var warnings = perHost.Select(p => p.Warning).Where(w => !string.IsNullOrWhiteSpace(w)).ToList();

        var rules = string.Join(", ", pins.Select(p => $"MAP {p.Host} {p.Ip}"));

        if (pins.Count > 0)
        {
            var summary = string.Join(", ", pins.Select(p => $"{p.Host}={p.Ip} ({p.Source}, {p.TcpConnectMs} ms)"));
            _log.Info($"Selected IPs: {summary}");
        }
        else
        {
            _log.Warn("Selected IPs: none - host-resolver-rules will be omitted");
        }

        if (!usedDoh)
        {
            var warning = "DoH is unavailable, system DNS fallback was used: " + string.Join("; ", warnings);
            _log.Warn(warning);
            return new IpPinResult(rules, pins, false, warning);
        }

        return new IpPinResult(rules, pins, true, warnings.Count > 0 ? string.Join("; ", warnings) : null);
    }

    private async Task<(IpPin? Pin, string Source, string? Warning)> ResolveHostAsync(
        string host,
        HashSet<string> blocked,
        bool preferDoh,
        CancellationToken ct)
    {
        (List<string> Addresses, string Source, string? Warning) resolved;
        if (preferDoh)
        {
            resolved = await ResolveAddressesAsync(host, preferDoh: true, ct).ConfigureAwait(false);
        }
        else
        {
            resolved = (
                FilterSpoofed(host, await ResolveSystemDnsAsync(host, ct).ConfigureAwait(false)),
                "system DNS",
                "DoH отключён в настройках");
        }

        var (addresses, source, warning) = resolved;

        if (addresses.Count == 0)
        {
            _log.Warn($"{host}: no A records resolved ({source})");
            return (null, source, warning ?? $"{host}: no A records");
        }

        _log.Info($"{host}: {addresses.Count} candidate(s) from {source}: {string.Join(", ", addresses)}");

        // A TCP handshake alone is not proof: blocked addresses accept TCP and
        // then kill the TLS ClientHello. Every candidate is probed with a real
        // TLS handshake under the host's SNI (BUG-03), in parallel so startup
        // costs at most one 2 s timeout instead of one per address.
        var candidates = addresses
            .Where(ip => !blocked.Contains(ip))
            .ToList();

        foreach (var skipped in addresses.Where(blocked.Contains))
        {
            _log.Warn($"{host}: {skipped} is in the blocked list (TLS blackhole), skipping");
        }

        var probes = await Task.WhenAll(candidates.Select(async ip =>
        {
            var probe = await ProbeAsync(host, ip, 443, TlsTimeoutMs, ct).ConfigureAwait(false);
            return (Ip: ip, probe.TcpOk, probe.TlsOk, Ms: probe.TlsOk ? probe.TlsMs : probe.TcpMs);
        })).ConfigureAwait(false);

        var tlsAlive = probes.FirstOrDefault(p => p.TlsOk);
        if (tlsAlive.Ip is not null)
        {
            _log.Info($"{host}: {tlsAlive.Ip} TLS handshake OK in {tlsAlive.Ms} ms (SNI {host})");
            return (new IpPin(host, tlsAlive.Ip, source, tlsAlive.Ms), source, warning);
        }

        var tcpAlive = probes.FirstOrDefault(p => p.TcpOk);
        if (tcpAlive.Ip is not null)
        {
            _log.Warn(
                $"{host}: no IP completed a TLS handshake; falling back to TCP-reachable {tcpAlive.Ip} " +
                "(the bypass was not filtering this probe)");
            return (
                new IpPin(host, tcpAlive.Ip, source, tcpAlive.Ms),
                source,
                warning ?? $"{host}: TLS probe failed for all candidates, TCP fallback used");
        }

        _log.Warn($"{host}: no reachable IPv4 address, host is not pinned");
        return (null, source, warning ?? $"{host}: no TCP/TLS-reachable address");
    }

    private async Task<(List<string> Addresses, string Source, string? Warning)> ResolveAddressesAsync(
        string host,
        bool preferDoh,
        CancellationToken ct)
    {
        string? dohWarning = null;
        if (preferDoh)
        {
            var (dohAddresses, warning) = await ResolveDohChainAsync(host, ct).ConfigureAwait(false);
            if (dohAddresses.Count > 0)
            {
                return (dohAddresses, "DoH", warning);
            }

            dohWarning = warning;
        }

        List<string> fallback;
        try
        {
            fallback = FilterSpoofed(host, await ResolveSystemDnsAsync(host, ct).ConfigureAwait(false));
        }
        catch (OperationCanceledException)
        {
            throw;
        }
        catch (Exception ex)
        {
            _log.Warn($"{host}: system DNS also failed: {ex.GetType().Name}: {ex.Message}");
            return (
                [],
                "system DNS",
                dohWarning ?? (preferDoh ? $"{host}: system DNS failed" : "DoH отключён в настройках"));
        }

        if (fallback.Count == 0)
        {
            return (fallback, "system DNS", dohWarning ?? (preferDoh ? null : "DoH отключён в настройках"));
        }

        var until = Environment.TickCount64 + UnverifiedMemoryMs;
        foreach (var ip in fallback)
        {
            _unverified[ip] = until;
        }

        if (!preferDoh)
        {
            _log.Warn(
                $"{host}: DoH disabled in settings, system DNS fallback " +
                $"({fallback.Count} unverified address(es))");
            return (fallback, "system DNS", "DoH отключён в настройках");
        }

        var text = string.IsNullOrWhiteSpace(dohWarning)
            ? $"{host}: system DNS fallback, {fallback.Count} unverified address(es)"
            : $"{host}: system DNS fallback after DoH failure ({dohWarning})";
        _log.Warn(text + " (addresses marked unverified)");
        return (fallback, "system DNS", text);
    }

    /// <summary>
    /// Tries every DoH provider in order. NXDOMAIN is not fatal while another provider is
    /// still untried; only when all of them are exhausted does the caller fall back to the
    /// system resolver. Returns the first non-empty answer set.
    /// </summary>
    private async Task<(List<string> Addresses, string? Warning)> ResolveDohChainAsync(
        string host,
        CancellationToken ct)
    {
        var endpoints = DohEndpoints;
        if (endpoints.Count == 0)
        {
            return ([], "no DoH endpoints configured");
        }

        var failures = new List<string>();
        var budget = Stopwatch.StartNew();

        foreach (var endpoint in endpoints)
        {
            ct.ThrowIfCancellationRequested();

            if (budget.ElapsedMilliseconds > DohTotalBudgetMs)
            {
                failures.Add($"budget of {DohTotalBudgetMs} ms exhausted");
                break;
            }

            var attempt = await TryDohAsync(endpoint, host, ct).ConfigureAwait(false);
            if (attempt.Addresses.Count > 0)
            {
                if (failures.Count > 0)
                {
                    _log.Warn(
                        $"{host}: DoH {Describe(endpoint)} answered after {failures.Count} failed provider(s): " +
                        $"{string.Join(", ", failures)}");
                }

                return (attempt.Addresses, null);
            }

            failures.Add($"{Describe(endpoint)}: {attempt.Reason}");
        }

        var warning = string.Join("; ", failures);
        _log.Warn($"{host}: no DoH provider returned an A record ({warning})");
        return ([], warning);
    }

    /// <summary>
    /// Proxy path: A records from DoH (Cloudflare, then Google, then Quad9), then system DNS.
    /// No TCP probing here - the proxy connects and probes in one step from its port range.
    /// </summary>
    public virtual Task<IReadOnlyList<string>> ResolveProxyCandidatesAsync(string host, CancellationToken ct) =>
        ResolveProxyCandidatesAsync(host, preferDoh: true, ct);

    /// <summary>
    /// Same as <see cref="ResolveProxyCandidatesAsync(string, CancellationToken)"/> but
    /// honours the DoH switch: when <paramref name="preferDoh"/> is false the system
    /// resolver is used directly (filtered and marked unverified).
    /// </summary>
    public virtual async Task<IReadOnlyList<string>> ResolveProxyCandidatesAsync(
        string host,
        bool preferDoh,
        CancellationToken ct)
    {
        if (IPAddress.TryParse(host, out var literal))
        {
            return literal.AddressFamily == AddressFamily.InterNetwork && !IsSpoofedAddress(host, out _)
                ? [host]
                : [];
        }

        var (addresses, _, _) = await ResolveAddressesAsync(host, preferDoh, ct).ConfigureAwait(false);
        return addresses;
    }

    private async Task<(List<string> Addresses, string Reason)> TryDohAsync(
        string endpoint,
        string host,
        CancellationToken ct)
    {
        using var attemptCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        attemptCts.CancelAfter(DohAttemptTimeoutMs);

        try
        {
            var url = $"{endpoint}?name={Uri.EscapeDataString(host)}&type=A";
            using var response = await _http.GetAsync(url, attemptCts.Token).ConfigureAwait(false);
            if (!response.IsSuccessStatusCode)
            {
                return ([], $"HTTP {(int)response.StatusCode}");
            }

            await using var stream = await response.Content.ReadAsStreamAsync(attemptCts.Token).ConfigureAwait(false);
            using var doc = await JsonDocument.ParseAsync(stream, cancellationToken: attemptCts.Token).ConfigureAwait(false);
            return ParseDoh(doc.RootElement, host);
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested)
        {
            return ([], $"timeout {DohAttemptTimeoutMs} ms");
        }
        catch (OperationCanceledException)
        {
            throw;
        }
        catch (Exception ex)
        {
            return ([], $"{ex.GetType().Name}: {ex.Message}");
        }
    }

    private (List<string> Addresses, string Reason) ParseDoh(JsonElement root, string host)
    {
        if (root.TryGetProperty("Status", out var status))
        {
            var code = status.GetInt32();
            if (code == 3)
            {
                return ([], "NXDOMAIN (status 3)");
            }

            if (code != 0)
            {
                return ([], $"status {code}");
            }
        }

        var result = new List<string>();
        if (!root.TryGetProperty("Answer", out var answers) || answers.ValueKind != JsonValueKind.Array)
        {
            return ([], "no Answer section");
        }

        foreach (var answer in answers.EnumerateArray())
        {
            if (!answer.TryGetProperty("type", out var type) || type.GetInt32() != 1)
            {
                continue;
            }

            if (!answer.TryGetProperty("data", out var data))
            {
                continue;
            }

            var value = data.GetString();
            if (string.IsNullOrWhiteSpace(value) || !IPAddress.TryParse(value, out var ip) ||
                ip.AddressFamily != AddressFamily.InterNetwork)
            {
                continue;
            }

            if (IsSpoofedAddress(value, out var why))
            {
                _log.Warn($"{host}: DoH answer {value} rejected ({why})");
                continue;
            }

            if (!result.Contains(value))
            {
                result.Add(value);
            }
        }

        return result.Count == 0 ? ([], "no A record") : (result, "");
    }

    /// <summary>
    /// Addresses the router hands out during DNS hijacking. 198.51.100.0/24 is TEST-NET-2:
    /// no public CDN lives there, so an answer from that range is always a substitution.
    /// </summary>
    internal static bool IsSpoofedAddress(string value, out string reason)
    {
        reason = "";

        if (!IPAddress.TryParse(value, out var ip) || ip.AddressFamily != AddressFamily.InterNetwork)
        {
            return false;
        }

        var bytes = ip.GetAddressBytes();
        if (bytes[0] == 198 && bytes[1] == 51 && bytes[2] == 100)
        {
            reason = "198.51.100.0/24 (TEST-NET-2), likely router DNS substitution";
            return true;
        }

        if (bytes[0] == 0)
        {
            reason = "0.0.0.0/8 is not a usable destination";
            return true;
        }

        return false;
    }

    /// <summary>System resolver. Virtual so tests can simulate a hijacked DNS server.</summary>
    protected virtual async Task<List<string>> ResolveSystemDnsAsync(string host, CancellationToken ct)
    {
        var addresses = await Dns.GetHostAddressesAsync(host, ct).ConfigureAwait(false);
        return addresses
            .Where(a => a.AddressFamily == AddressFamily.InterNetwork)
            .Select(a => a.ToString())
            .Distinct()
            .ToList();
    }

    /// <summary>Drops router-substituted answers (BUG-51) and duplicate addresses.</summary>
    private List<string> FilterSpoofed(string host, List<string> addresses)
    {
        var result = new List<string>(addresses.Count);

        foreach (var ip in addresses)
        {
            if (IsSpoofedAddress(ip, out var why))
            {
                _log.Warn($"{host}: system DNS answer {ip} rejected ({why})");
                continue;
            }

            if (!result.Contains(ip))
            {
                result.Add(ip);
            }
        }

        return result;
    }

    private static string Describe(string endpoint) =>
        Uri.TryCreate(endpoint, UriKind.Absolute, out var uri) ? uri.Host : endpoint;

    /// <summary>
    /// Connects TCP and then performs a real TLS handshake with the host name as
    /// SNI, validating the certificate chain. Returns both facts and the time of
    /// the handshake (or the TCP connect when TLS failed).
    /// </summary>
    private static async Task<(bool TcpOk, bool TlsOk, long TlsMs, long TcpMs)> ProbeAsync(
        string host,
        string ip,
        int port,
        int timeoutMs,
        CancellationToken ct)
    {
        using var client = new TcpClient();
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
        timeout.CancelAfter(timeoutMs);
        var sw = Stopwatch.StartNew();
        ct.ThrowIfCancellationRequested();

        try
        {
            await client.ConnectAsync(IPAddress.Parse(ip), port, timeout.Token).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested)
        {
            return (false, false, 0, sw.ElapsedMilliseconds);
        }
        catch (OperationCanceledException)
        {
            throw;
        }
        catch (SocketException)
        {
            return (false, false, 0, sw.ElapsedMilliseconds);
        }

        var tcpMs = sw.ElapsedMilliseconds;

        try
        {
            await using var ssl = new SslStream(client.GetStream(), leaveInnerStreamOpen: false);
            var options = new SslClientAuthenticationOptions
            {
                TargetHost = host,
                CertificateRevocationCheckMode = System.Security.Cryptography.X509Certificates.X509RevocationMode.NoCheck
            };

            await ssl.AuthenticateAsClientAsync(options, timeout.Token).ConfigureAwait(false);
            sw.Stop();
            return (true, ssl.IsAuthenticated, sw.ElapsedMilliseconds, tcpMs);
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested)
        {
            return (true, false, 0, tcpMs);
        }
        catch (OperationCanceledException)
        {
            throw;
        }
        catch (AuthenticationException)
        {
            return (true, false, 0, tcpMs);
        }
        catch (IOException)
        {
            return (true, false, 0, tcpMs);
        }
        catch (SocketException)
        {
            return (true, false, 0, tcpMs);
        }
    }
}
