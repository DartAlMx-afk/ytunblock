using System.Buffers;
using System.Collections.Concurrent;
using System.Diagnostics;
using System.Net;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Authentication;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using YtUnblock.App.Models;

namespace YtUnblock.App.Services;

/// <summary>
/// Loopback-only HTTP CONNECT proxy for the embedded WebView2.
/// Every upstream socket is bound to a local port from <see cref="BypassPorts.Min"/>..<see cref="BypassPorts.Max"/>
/// before it connects, so winws can filter exactly that range and nothing else on the machine is touched.
/// Host names are resolved over DoH through <see cref="IpPinService"/>; TLS bytes are never inspected.
/// Each candidate endpoint is probed (TCP + TLS ServerHello) before the client gets "200",
/// so a CDN node that accepts TCP but silently drops everything is skipped in ~4 s (BUG-45).
/// </summary>
public sealed class LocalProxyServer : IDisposable
{
    private const int MaxConnections = 90;
    private const int TunnelWarnThreshold = 80;
    private const int DefaultConnectTimeoutMs = 2000;
    private const int DefaultFirstByteTimeoutMs = 4000;
    private const int DeadEndpointCooldownMs = 10 * 60 * 1000;
    private const int FreshEndpointMs = 15 * 1000;
    private const int MaxCandidatesPerConnect = 5;
    private const int MaxHealthEntries = 2048;
    private const int EstablishTimeoutSeconds = 30;
    private const int HeaderTimeoutSeconds = 10;
    private const int MaxHeaderBytes = 32 * 1024;
    private const int BufferSize = 64 * 1024;
    private const int DnsCacheSeconds = 60;
    private const int DnsCacheEntries = 256;
    private const int UnverifiedWarnIntervalMs = 60 * 1000;
    private const int IdleTimeoutMs = 30 * 60 * 1000;
    private const int IdleSweepMs = 30 * 1000;

    private readonly AppLogger _log;
    private readonly IpPinService _resolver;
    private readonly AppSettings? _settings;
    private readonly HashSet<string> _blockedIps;
    private readonly OutboundPortAllocator _ports = new(BypassPorts.Min, BypassPorts.Max);
    private readonly SemaphoreSlim _slots = new(MaxConnections, MaxConnections);
    private readonly ConcurrentDictionary<long, LiveTunnel> _live = new();
    private readonly ConcurrentDictionary<string, CachedAddresses> _dns = new(StringComparer.OrdinalIgnoreCase);
    private readonly ConcurrentDictionary<string, long> _unverifiedWarned = new(StringComparer.OrdinalIgnoreCase);
    private int _tunnelWarned;

    /// <summary>IP address -> recent liveness/first-byte statistics shared by all tunnels.</summary>
    private readonly ConcurrentDictionary<string, EndpointHealth> _health = new(StringComparer.OrdinalIgnoreCase);

    private TcpListener? _listener;
    private CancellationTokenSource? _cts;
    private Task? _acceptLoop;
    private long _nextId;
    private int _activeConnections;
    private int _totalConnections;
    private int _portExhaustedLogged;
    private bool _dohCacheState;
    private bool _disposed;

    public LocalProxyServer(
        AppLogger log,
        IpPinService resolver,
        IReadOnlyCollection<string>? blockedIps = null,
        AppSettings? settings = null)
    {
        _log = log;
        _resolver = resolver;
        _settings = settings;
        _blockedIps = new HashSet<string>(blockedIps ?? [], StringComparer.OrdinalIgnoreCase);
        _dohCacheState = settings?.DohEnabled ?? true;
    }

    /// <summary>Loopback port the browser must use. Valid once <see cref="Start"/> has returned.</summary>
    public int Port { get; private set; }

    public bool IsRunning => _listener is not null;

    public int ActiveConnections => Volatile.Read(ref _activeConnections);

    public int TotalConnections => Volatile.Read(ref _totalConnections);

    /// <summary>Binds 127.0.0.1 on an OS-chosen port and starts accepting. Safe to call twice.</summary>
    public void Start()
    {
        ObjectDisposedException.ThrowIf(_disposed, this);

        if (_listener is not null)
        {
            return;
        }

        var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Server.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ExclusiveAddressUse, true);
        listener.Start(backlog: 512);

        Port = ((IPEndPoint)listener.LocalEndpoint).Port;
        _listener = listener;
        _cts = new CancellationTokenSource();
        _acceptLoop = Task.Run(() => AcceptLoopAsync(listener, _cts.Token), CancellationToken.None);

        _log.Info(
            $"Proxy listening on 127.0.0.1:{Port}; outbound local ports {BypassPorts.Min}-{BypassPorts.Max}; " +
            $"max {MaxConnections} tunnels");
    }

    public void Stop()
    {
        var listener = Interlocked.Exchange(ref _listener, null);
        var cts = Interlocked.Exchange(ref _cts, null);

        if (listener is null && cts is null)
        {
            return;
        }

        try
        {
            cts?.Cancel();
        }
        catch (ObjectDisposedException)
        {
            // ignored
        }

        try
        {
            listener?.Stop();
        }
        catch (Exception ex)
        {
            _log.Warn($"Proxy listener stop failed: {ex.GetType().Name}: {ex.Message}");
        }

        foreach (var tunnel in _live.Values)
        {
            tunnel.Close();
        }

        _live.Clear();

        try
        {
            _acceptLoop?.Wait(TimeSpan.FromSeconds(2));
        }
        catch (Exception ex)
        {
            _log.Warn($"Proxy accept loop did not finish cleanly: {ex.GetType().Name}: {ex.Message}");
        }

        _acceptLoop = null;
        cts?.Dispose();
        _log.Info($"Proxy stopped; {TotalConnections} tunnel(s) served this session");
    }

    private async Task AcceptLoopAsync(TcpListener listener, CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            Socket client;
            try
            {
                client = await listener.AcceptSocketAsync(ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (ObjectDisposedException)
            {
                break;
            }
            catch (SocketException ex)
            {
                if (ct.IsCancellationRequested)
                {
                    break;
                }

                _log.Warn($"Proxy accept failed: {ex.SocketErrorCode}");
                continue;
            }

            _ = HandleClientAsync(client, ct);
        }
    }

    private async Task HandleClientAsync(Socket client, CancellationToken ct)
    {
        var id = Interlocked.Increment(ref _nextId);

        if (!_slots.Wait(0))
        {
            _log.Warn($"Proxy #{id} rejected: {MaxConnections} tunnels are already open");
            try
            {
                client.NoDelay = true;
                await SendTextAsync(client, 503, "Service Unavailable", "proxy is busy", ct).ConfigureAwait(false);
            }
            catch
            {
                // ignored
            }

            client.Dispose();
            return;
        }

        Interlocked.Increment(ref _activeConnections);
        Interlocked.Increment(ref _totalConnections);
        WarnIfTunnelPressure(id);

        var tunnel = new LiveTunnel(client);
        _live[id] = tunnel;

        try
        {
            client.NoDelay = true;

            using var headerCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            headerCts.CancelAfter(TimeSpan.FromSeconds(HeaderTimeoutSeconds));

            var request = await ReadRequestAsync(client, headerCts.Token).ConfigureAwait(false);
            if (request is null)
            {
                return;
            }

            if (request.Method == "CONNECT")
            {
                await HandleConnectAsync(id, tunnel, request, ct).ConfigureAwait(false);
            }
            else
            {
                await HandlePlainHttpAsync(id, tunnel, request, ct).ConfigureAwait(false);
            }
        }
        catch (OperationCanceledException)
        {
            // App shutdown or a per-connection timeout: nothing to report.
        }
        catch (SocketException ex)
        {
            _log.Warn($"Proxy #{id} socket error: {ex.SocketErrorCode}");
        }
        catch (IOException ex)
        {
            _log.Warn($"Proxy #{id} I/O error: {ex.Message}");
        }
        catch (Exception ex)
        {
            _log.Warn($"Proxy #{id} failed: {ex.GetType().Name}: {ex.Message}");
        }
        finally
        {
            tunnel.Close();
            _live.TryRemove(id, out _);
            Interlocked.Decrement(ref _activeConnections);
            _slots.Release();

            if (Volatile.Read(ref _tunnelWarned) != 0
                && Volatile.Read(ref _activeConnections) <= TunnelWarnThreshold)
            {
                Interlocked.Exchange(ref _tunnelWarned, 0);
            }
        }
    }

    /// <summary>
    /// Warns once per crossing when the tunnel count approaches the connection limit, together
    /// with the number of outbound ports still free (BUG-08). Re-armed after the count drops.
    /// </summary>
    private void WarnIfTunnelPressure(long id)
    {
        var active = Volatile.Read(ref _activeConnections);
        if (active <= TunnelWarnThreshold || Interlocked.Exchange(ref _tunnelWarned, 1) != 0)
        {
            return;
        }

        _log.Warn(
            $"Proxy: {active}/{MaxConnections} tunnels open (warn at {TunnelWarnThreshold}), " +
            $"{_ports.FreeCount}/{_ports.Capacity} outbound ports free" +
            (id > 0 ? $" (tunnel #{id})" : ""));
    }

    private async Task HandleConnectAsync(long id, LiveTunnel tunnel, ProxyRequest request, CancellationToken ct)
    {
        var host = request.Host;
        var port = request.Port;

        Outbound? outbound = null;
        using (var establishCts = CancellationTokenSource.CreateLinkedTokenSource(ct))
        {
            establishCts.CancelAfter(TimeSpan.FromSeconds(EstablishTimeoutSeconds));
            try
            {
                outbound = await ConnectOutboundAsync(host, port, establishCts.Token).ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (!ct.IsCancellationRequested)
            {
                _log.Warn($"Proxy #{id} CONNECT {host}:{port} gave up after {EstablishTimeoutSeconds} s");
            }
        }

        if (outbound is null)
        {
            await SendTextAsync(tunnel.Client, 502, "Bad Gateway", "no reachable upstream", ct).ConfigureAwait(false);
            return;
        }

        tunnel.Upstream = outbound.Socket;
        var sw = Stopwatch.StartNew();

        try
        {
            await SendAllAsync(tunnel.Client, "HTTP/1.1 200 Connection Established\r\n\r\n"u8.ToArray(), ct)
                .ConfigureAwait(false);

            _log.Info(
                $"Proxy #{id} CONNECT {host}:{port} -> {outbound.Ip}:{port} from local port {outbound.LocalPort}");

            if (request.Leftover.Length > 0)
            {
                await SendAllAsync(outbound.Socket, request.Leftover, ct).ConfigureAwait(false);
            }

            var counters = new TunnelCounters();
            using var tunnelCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            var up = PumpAsync(tunnel.Client, outbound.Socket, counters, toUpstream: true, tunnelCts);
            var down = PumpAsync(outbound.Socket, tunnel.Client, counters, toUpstream: false, tunnelCts);

            await RelayUntilDoneAsync(id, host, port, counters, up, down, tunnel, tunnelCts, ct)
                .ConfigureAwait(false);

            sw.Stop();
            _log.Info(
                $"Proxy #{id} closed {host}:{port} local port {outbound.LocalPort}: " +
                $"{counters.UpstreamBytes} B up / {counters.DownstreamBytes} B down in {sw.ElapsedMilliseconds} ms");
        }
        finally
        {
            _ports.Release(outbound.LocalPort);
        }
    }

    private async Task HandlePlainHttpAsync(long id, LiveTunnel tunnel, ProxyRequest request, CancellationToken ct)
    {
        if (!Uri.TryCreate(request.Target, UriKind.Absolute, out var uri)
            || !string.Equals(uri.Scheme, Uri.UriSchemeHttp, StringComparison.OrdinalIgnoreCase)
            || string.IsNullOrWhiteSpace(uri.Host))
        {
            _log.Warn($"Proxy #{id} unsupported request target '{SanitizeTarget(request.Target)}' (501)");
            await SendTextAsync(
                tunnel.Client,
                501,
                "Not Implemented",
                "only CONNECT and absolute http:// requests are supported",
                ct).ConfigureAwait(false);
            return;
        }

        var host = uri.Host;
        var port = uri.Port;
        var path = string.IsNullOrEmpty(uri.PathAndQuery) ? "/" : uri.PathAndQuery;

        var requestBytes = BuildOriginRequest(request, uri, path);
        if (requestBytes is null)
        {
            _log.Warn($"Proxy #{id} malformed request line for {host}:{port} (501)");
            await SendTextAsync(tunnel.Client, 501, "Not Implemented", "malformed request", ct).ConfigureAwait(false);
            return;
        }

        Outbound? outbound = null;
        using (var establishCts = CancellationTokenSource.CreateLinkedTokenSource(ct))
        {
            establishCts.CancelAfter(TimeSpan.FromSeconds(EstablishTimeoutSeconds));
            try
            {
                outbound = await ConnectOutboundAsync(host, port, establishCts.Token).ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (!ct.IsCancellationRequested)
            {
                _log.Warn($"Proxy #{id} HTTP {host}:{port} gave up after {EstablishTimeoutSeconds} s");
            }
        }

        if (outbound is null)
        {
            await SendTextAsync(tunnel.Client, 502, "Bad Gateway", "no reachable upstream", ct).ConfigureAwait(false);
            return;
        }

        tunnel.Upstream = outbound.Socket;
        var sw = Stopwatch.StartNew();

        try
        {
            _log.Info(
                $"Proxy #{id} HTTP {request.Method} {host}:{port} -> {outbound.Ip}:{port} " +
                $"from local port {outbound.LocalPort}");

            await SendAllAsync(outbound.Socket, requestBytes, ct).ConfigureAwait(false);

            var counters = new TunnelCounters();
            using var tunnelCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            var up = PumpAsync(tunnel.Client, outbound.Socket, counters, toUpstream: true, tunnelCts);
            var down = PumpAsync(outbound.Socket, tunnel.Client, counters, toUpstream: false, tunnelCts);

            await RelayUntilDoneAsync(id, host, port, counters, up, down, tunnel, tunnelCts, ct)
                .ConfigureAwait(false);

            sw.Stop();
            _log.Info(
                $"Proxy #{id} HTTP done {host}:{port} local port {outbound.LocalPort}: " +
                $"{counters.UpstreamBytes} B up / {counters.DownstreamBytes} B down in {sw.ElapsedMilliseconds} ms");
        }
        finally
        {
            _ports.Release(outbound.LocalPort);
        }
    }

    /// <summary>
    /// Rewrites "GET http://host/path HTTP/1.1" to origin form, drops hop-by-hop proxy
    /// headers and asks the server to close so the raw response can be relayed until EOF.
    /// </summary>
    private static byte[]? BuildOriginRequest(ProxyRequest request, Uri uri, string path)
    {
        var lines = request.HeaderText.Split("\r\n", StringSplitOptions.None);
        if (lines.Length == 0)
        {
            return null;
        }

        var parts = lines[0].Split(' ', StringSplitOptions.RemoveEmptyEntries);
        if (parts.Length != 3 || !parts[2].StartsWith("HTTP/", StringComparison.OrdinalIgnoreCase))
        {
            return null;
        }

        var sb = new StringBuilder();
        sb.Append(parts[0]).Append(' ').Append(path).Append(' ').Append(parts[2]).Append("\r\n");

        for (var i = 1; i < lines.Length; i++)
        {
            var line = lines[i];
            if (line.Length == 0)
            {
                continue;
            }

            var colon = line.IndexOf(':');
            if (colon <= 0)
            {
                return null;
            }

            var name = line[..colon].Trim();
            if (name.Equals("Proxy-Connection", StringComparison.OrdinalIgnoreCase)
                || name.Equals("Proxy-Authorization", StringComparison.OrdinalIgnoreCase)
                || name.Equals("Connection", StringComparison.OrdinalIgnoreCase)
                || name.Equals("Keep-Alive", StringComparison.OrdinalIgnoreCase))
            {
                continue;
            }

            sb.Append(line).Append("\r\n");
        }

        sb.Append("Connection: close\r\n\r\n");

        // Latin-1 keeps every header byte intact, unlike UTF-8.
        var head = Encoding.Latin1.GetBytes(sb.ToString());
        if (request.Leftover.Length == 0)
        {
            return head;
        }

        var combined = new byte[head.Length + request.Leftover.Length];
        Buffer.BlockCopy(head, 0, combined, 0, head.Length);
        Buffer.BlockCopy(request.Leftover, 0, combined, head.Length, request.Leftover.Length);
        return combined;
    }

    private async Task<Outbound?> ConnectOutboundAsync(string host, int port, CancellationToken ct)
    {
        IReadOnlyList<string> addresses;
        try
        {
            addresses = await ResolveCachedAsync(host, ct).ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
            throw;
        }
        catch (Exception ex)
        {
            _log.Warn($"Proxy: DNS for {host} failed: {ex.GetType().Name}: {ex.Message}");
            return null;
        }

        if (addresses.Count == 0)
        {
            _log.Warn($"Proxy: no IPv4 address for {host}");
            return null;
        }

        var now = Environment.TickCount64;
        var reachable = new List<string>(addresses.Count);
        foreach (var ip in addresses)
        {
            if (_blockedIps.Contains(ip))
            {
                _log.Warn($"Proxy: {host} -> {ip} is blocked (TLS blackhole), skipping");
                continue;
            }

            reachable.Add(ip);
        }

        // Candidates that worked recently go first, unknown ones next, dead ones are skipped
        // until their cooldown expires. This keeps a good CDN node sticky across connections
        // without pinning it forever (a node that stops answering becomes dead again).
        var ordered = reachable
            .Select(ip => (Ip: ip, Health: GetHealth(ip)))
            .OrderBy(x => HealthRank(x.Health, now))
            .ThenByDescending(x => x.Health is null ? 0 : Volatile.Read(ref x.Health.LastGoodTicks))
            .ThenBy(x => x.Health is null || x.Health.AvgFirstByteMs <= 0 ? int.MaxValue : x.Health.AvgFirstByteMs)
            .Select(x => x.Ip)
            .Take(MaxCandidatesPerConnect)
            .ToList();

        var attempts = 0;
        var inCooldown = 0;

        foreach (var ip in ordered)
        {
            var health = GetHealth(ip);
            if (health is not null && Volatile.Read(ref health.DeadUntilTicks) > Environment.TickCount64)
            {
                inCooldown++;
                continue;
            }

            ct.ThrowIfCancellationRequested();
            attempts++;
            WarnIfUnverified(host, ip);

            if (!CdnFailoverEnabled || port != 443)
            {
                var (plain, plainFailure, plainDetail) = await ConnectOnceAsync(ip, port, ct).ConfigureAwait(false);
                if (plain is not null)
                {
                    MarkEndpointAlive(ip, -1);
                    return plain;
                }

                if (plainFailure == ConnectFailure.Bind)
                {
                    return null;
                }

                MarkEndpointDead(ip, port, plainDetail);
                continue;
            }

            if (IsFreshEndpoint(ip))
            {
                // The node proved itself within the last FreshEndpointMs (a probe or a live
                // tunnel): one TCP connection is enough, no probe socket (BUG-50).
                var (warm, warmFailure, warmDetail) = await ConnectOnceAsync(ip, port, ct).ConfigureAwait(false);
                if (warm is not null)
                {
                    MarkEndpointAlive(ip, -1);
                    return warm;
                }

                if (warmFailure == ConnectFailure.Bind)
                {
                    return null;
                }

                MarkEndpointDead(ip, port, warmDetail);
                continue;
            }

            // Unknown node: the liveness probe and the tunnel connect run in parallel, so the
            // first CONNECT costs max(probe, connect) instead of probe + connect (BUG-50).
            // The connected socket is handed over only if the probe confirmed the node.
            var probeTask = ProbeEndpointAsync(host, ip, port, ConnectTimeoutMs, FirstByteTimeoutMs, ct);
            var connectTask = ConnectOnceAsync(ip, port, ct);
            ProbeResult probe;
            (Outbound? Outbound, ConnectFailure Failure, string Detail) connected;
            try
            {
                probe = await probeTask.ConfigureAwait(false);
                connected = await connectTask.ConfigureAwait(false);
            }
            catch
            {
                // A failed/cancelled probe must not leak the parallel connect's
                // socket and local port: observe both tasks and release any
                // outbound socket that completes after this point.
                _ = probeTask.ContinueWith(
                    static t => _ = t.Exception,
                    CancellationToken.None,
                    TaskContinuationOptions.OnlyOnFaulted | TaskContinuationOptions.ExecuteSynchronously,
                    TaskScheduler.Default);
                _ = connectTask.ContinueWith(
                    t =>
                    {
                        _ = t.Exception;
                        if (t.IsCompletedSuccessfully)
                        {
                            DiscardOutbound(t.Result.Outbound);
                        }
                    },
                    CancellationToken.None,
                    TaskContinuationOptions.ExecuteSynchronously,
                    TaskScheduler.Default);
                throw;
            }

            var (outbound, failure, detail) = connected;

            if (probe.Status == EndpointProbeStatus.Unavailable)
            {
                // The local port range is exhausted: another endpoint cannot help.
                DiscardOutbound(outbound);
                return null;
            }

            if (probe.Status == EndpointProbeStatus.Dead)
            {
                DiscardOutbound(outbound);
                MarkEndpointDead(ip, port, probe.Reason);
                continue;
            }

            MarkEndpointAlive(ip, probe.FirstByteMs);
            _log.Info($"Proxy: {host} -> {ip}:{port} alive, first byte {probe.FirstByteMs} ms");

            if (outbound is not null)
            {
                return outbound;
            }

            if (failure == ConnectFailure.Bind)
            {
                // The probe socket may have held the last free port while the connect ran.
                // It is released by now, so one more attempt can still succeed.
                var (retry, _, _) = await ConnectOnceAsync(ip, port, ct).ConfigureAwait(false);
                if (retry is not null)
                {
                    MarkEndpointAlive(ip, -1);
                    return retry;
                }

                return null;
            }

            MarkEndpointDead(ip, port, detail);
        }

        var cooldownNote = inCooldown > 0 ? $", {inCooldown} in {DeadEndpointCooldownMs / 60000} min cooldown" : "";
        _log.Error(
            $"Proxy: {host}:{port} has no live endpoint after {attempts} attempt(s){cooldownNote} - returning 502");
        return null;
    }

    /// <summary>
    /// TCP-connects to one candidate, then (for TLS ports) requires the server to answer the
    /// ClientHello within <c>firstByteTimeoutMs</c>. The TLS bytes are ours and are thrown away:
    /// the real client handshake happens later on a fresh socket, so nothing is consumed.
    /// </summary>
    private async Task<ProbeResult> ProbeEndpointAsync(
        string host,
        string ip,
        int port,
        int connectTimeoutMs,
        int firstByteTimeoutMs,
        CancellationToken ct)
    {
        var socket = TryBindOutboundPort(out var localPort);
        if (socket is null)
        {
            LogPortRangeExhausted();
            return new ProbeResult(EndpointProbeStatus.Unavailable, 0, "no local port");
        }

        try
        {
            using (var connectCts = CancellationTokenSource.CreateLinkedTokenSource(ct))
            {
                connectCts.CancelAfter(connectTimeoutMs);
                try
                {
                    await socket.ConnectAsync(new IPEndPoint(IPAddress.Parse(ip), port), connectCts.Token)
                        .ConfigureAwait(false);
                }
                catch (OperationCanceledException) when (!ct.IsCancellationRequested)
                {
                    return new ProbeResult(EndpointProbeStatus.Dead, 0, $"TCP connect > {connectTimeoutMs} ms");
                }
                catch (SocketException ex)
                {
                    return new ProbeResult(EndpointProbeStatus.Dead, 0, $"TCP connect {ex.SocketErrorCode}");
                }
            }

            if (port != 443)
            {
                return new ProbeResult(EndpointProbeStatus.Alive, 0, "tcp");
            }

            var hello = Stopwatch.StartNew();
            SslStream? ssl = null;
            NetworkStream? network = null;
            try
            {
                network = new NetworkStream(socket, ownsSocket: false);
                ssl = new SslStream(network, leaveInnerStreamOpen: true);
                using var helloCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                helloCts.CancelAfter(firstByteTimeoutMs);

                var options = new SslClientAuthenticationOptions
                {
                    TargetHost = host,
                    // Liveness only: the real certificate is validated by the browser.
                    RemoteCertificateValidationCallback = static (_, _, _, _) => true,
                    CertificateRevocationCheckMode = X509RevocationMode.NoCheck
                };

                await ssl.AuthenticateAsClientAsync(options, helloCts.Token).ConfigureAwait(false);
                hello.Stop();
                return new ProbeResult(EndpointProbeStatus.Alive, (int)hello.ElapsedMilliseconds, "tls");
            }
            catch (OperationCanceledException) when (!ct.IsCancellationRequested)
            {
                return new ProbeResult(
                    EndpointProbeStatus.Dead,
                    0,
                    $"no TLS ServerHello in {firstByteTimeoutMs} ms");
            }
            catch (AuthenticationException ex)
            {
                return new ProbeResult(EndpointProbeStatus.Dead, 0, $"TLS handshake failed: {ex.Message}");
            }
            catch (IOException ex)
            {
                return new ProbeResult(EndpointProbeStatus.Dead, 0, $"TLS I/O: {ex.Message}");
            }
            catch (SocketException ex)
            {
                return new ProbeResult(EndpointProbeStatus.Dead, 0, $"TLS socket {ex.SocketErrorCode}");
            }
            finally
            {
                // A close_notify on a half-open CDN socket is irrelevant to liveness.
                if (ssl is not null)
                {
                    try
                    {
                        ssl.Dispose();
                    }
                    catch
                    {
                        // ignored
                    }
                }

                if (network is not null)
                {
                    try
                    {
                        network.Dispose();
                    }
                    catch
                    {
                        // ignored
                    }
                }
            }
        }
        finally
        {
            try
            {
                socket.Dispose();
            }
            catch
            {
                // ignored
            }

            _ports.Release(localPort);
        }
    }

    private async Task<(Outbound? Outbound, ConnectFailure Failure, string Detail)> ConnectOnceAsync(
        string ip,
        int port,
        CancellationToken ct)
    {
        var socket = TryBindOutboundPort(out var localPort);
        if (socket is null)
        {
            LogPortRangeExhausted();
            return (null, ConnectFailure.Bind, "no local port");
        }

        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
        timeout.CancelAfter(ConnectTimeoutMs);

        try
        {
            await socket.ConnectAsync(new IPEndPoint(IPAddress.Parse(ip), port), timeout.Token)
                .ConfigureAwait(false);
            return (new Outbound(socket, localPort, ip), ConnectFailure.None, "");
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested)
        {
            socket.Dispose();
            _ports.Release(localPort);
            return (null, ConnectFailure.Timeout, $"TCP connect > {ConnectTimeoutMs} ms");
        }
        catch (SocketException ex)
        {
            socket.Dispose();
            _ports.Release(localPort);
            return (null, ConnectFailure.Socket, $"TCP connect {ex.SocketErrorCode}");
        }
        catch
        {
            socket.Dispose();
            _ports.Release(localPort);
            throw;
        }
    }

    private int ConnectTimeoutMs =>
        Math.Clamp(_settings?.ConnectTimeoutMs ?? DefaultConnectTimeoutMs, 500, 30_000);

    private int FirstByteTimeoutMs =>
        Math.Clamp(_settings?.FirstByteTimeoutMs ?? DefaultFirstByteTimeoutMs, 500, 30_000);

    private bool CdnFailoverEnabled => _settings?.CdnFailover ?? true;

    /// <summary>
    /// Clears the dead-node cooldown for every endpoint. Called before one automatic
    /// retry after a 502 (BUG-70/45): the nodes may have been marked dead by a port
    /// clash rather than by a real outage, and the 10-minute wait would fail the download.
    /// </summary>
    public void ResetEndpointCooldowns()
    {
        var now = Environment.TickCount64;
        var cleared = 0;
        foreach (var pair in _health)
        {
            if (Volatile.Read(ref pair.Value.DeadUntilTicks) <= now)
            {
                continue;
            }

            lock (pair.Value)
            {
                pair.Value.DeadUntilTicks = 0;
            }

            cleared++;
        }

        _log.Info($"Proxy: endpoint cooldowns reset ({cleared} node(s) were waiting)");
    }

    /// <summary>
    /// Drops all learned endpoint state (dead cooldowns, freshness and latency samples).
    /// Called when the bypass strategy changes: nodes judged dead under the previous
    /// strategy say nothing about the new one.
    /// </summary>
    public void ResetEndpointHealth()
    {
        foreach (var pair in _health)
        {
            lock (pair.Value)
            {
                pair.Value.DeadUntilTicks = 0;
                pair.Value.LastGoodTicks = 0;
                pair.Value.Samples = 0;
                pair.Value.AvgFirstByteMs = 0;
            }
        }

        _log.Info($"Proxy: endpoint health reset ({_health.Count} node(s))");
    }

    private EndpointHealth? GetHealth(string ip) =>
        _health.TryGetValue(ip, out var health) ? health : null;

    /// <summary>A probe or a live tunnel to this IP finished within the freshness window.</summary>
    private bool IsFreshEndpoint(string ip)
    {
        var health = GetHealth(ip);
        if (health is null)
        {
            return false;
        }

        var good = Volatile.Read(ref health.LastGoodTicks);
        return good > 0 && Environment.TickCount64 - good <= FreshEndpointMs;
    }

    private void DiscardOutbound(Outbound? outbound)
    {
        if (outbound is null)
        {
            return;
        }

        try
        {
            outbound.Socket.Dispose();
        }
        catch
        {
            // ignored
        }
        finally
        {
            _ports.Release(outbound.LocalPort);
        }
    }

    /// <summary>
    /// Logs, at most once per minute per IP, that the address came from the system resolver
    /// after every DoH provider failed (BUG-51). Such an IP has not been confirmed by an
    /// independent resolver and may be a router substitution.
    /// </summary>
    private void WarnIfUnverified(string host, string ip)
    {
        if (!_resolver.IsUnverified(ip))
        {
            _unverifiedWarned.TryRemove(ip, out _);
            return;
        }

        var now = Environment.TickCount64;
        if (_unverifiedWarned.TryGetValue(ip, out var last) && now - last < UnverifiedWarnIntervalMs)
        {
            return;
        }

        _unverifiedWarned[ip] = now;
        _log.Warn(
            $"Proxy: {host} -> {ip} is unverified (system DNS fallback, no DoH provider answered); " +
            "using it only until the TLS probe rejects it");
    }

    private static int HealthRank(EndpointHealth? health, long now)
    {
        if (health is null)
        {
            return 1;
        }

        if (Volatile.Read(ref health.DeadUntilTicks) > now)
        {
            return 3;
        }

        return Volatile.Read(ref health.LastGoodTicks) > 0 ? 0 : 2;
    }

    private void MarkEndpointAlive(string ip, int firstByteMs)
    {
        if (_health.Count >= MaxHealthEntries && !_health.ContainsKey(ip))
        {
            _health.Clear();
        }

        var health = _health.GetOrAdd(ip, static _ => new EndpointHealth());
        lock (health)
        {
            health.DeadUntilTicks = 0;
            health.LastGoodTicks = Environment.TickCount64;

            if (firstByteMs >= 0)
            {
                health.Samples = Math.Min(health.Samples + 1, 64);
                health.AvgFirstByteMs = health.Samples == 1
                    ? firstByteMs
                    : (int)(((long)health.AvgFirstByteMs * (health.Samples - 1) + firstByteMs) / health.Samples);
            }
        }
    }

    private void MarkEndpointDead(string ip, int port, string reason)
    {
        if (_health.Count >= MaxHealthEntries && !_health.ContainsKey(ip))
        {
            _health.Clear();
        }

        var health = _health.GetOrAdd(ip, static _ => new EndpointHealth());
        lock (health)
        {
            health.DeadUntilTicks = Environment.TickCount64 + DeadEndpointCooldownMs;
        }

        _log.Warn($"Proxy: {ip}:{port} endpoint dead ({reason}), trying next");
    }

    private void LogPortRangeExhausted()
    {
        if (Interlocked.Exchange(ref _portExhaustedLogged, 1) == 0)
        {
            _log.Warn(
                $"Proxy: no bindable local port in {BypassPorts.Min}-{BypassPorts.Max} " +
                $"({_ports.FreeCount}/{_ports.Capacity} free, {ActiveConnections}/{MaxConnections} tunnels); " +
                "new CONNECT requests get 502 until a port is free.");
        }
    }

    /// <summary>
    /// Binds a socket to the next free port of the outbound range. SO_REUSEADDR lets a port
    /// that is still in TIME_WAIT be reused; uniqueness among live tunnels is guaranteed by
    /// the allocator, not by the OS.
    /// </summary>
    private Socket? TryBindOutboundPort(out int localPort)
    {
        localPort = 0;
        var capacity = _ports.Capacity;

        for (var attempt = 0; attempt < capacity; attempt++)
        {
            if (!_ports.TryAcquire(out var candidate))
            {
                return null;
            }

            var socket = new Socket(AddressFamily.InterNetwork, SocketType.Stream, ProtocolType.Tcp);
            try
            {
                socket.NoDelay = true;
                socket.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
                socket.Bind(new IPEndPoint(IPAddress.Any, candidate));
                localPort = candidate;
                return socket;
            }
            catch (SocketException ex)
            {
                socket.Dispose();
                _ports.Release(candidate);
                if (ex.SocketErrorCode is not (SocketError.AddressAlreadyInUse
                    or SocketError.AccessDenied
                    or SocketError.AddressNotAvailable))
                {
                    _log.Warn($"Proxy: bind to port {candidate} failed: {ex.SocketErrorCode}");
                }
            }
        }

        return null;
    }

    private async Task<IReadOnlyList<string>> ResolveCachedAsync(string host, CancellationToken ct)
    {
        var preferDoh = _settings?.DohEnabled ?? true;
        if (preferDoh != _dohCacheState)
        {
            _dohCacheState = preferDoh;
            _dns.Clear();
        }

        if (_dns.TryGetValue(host, out var cached) && cached.ExpiresAt > DateTime.UtcNow)
        {
            return cached.Addresses;
        }

        var addresses = await _resolver.ResolveProxyCandidatesAsync(host, preferDoh, ct).ConfigureAwait(false);
        if (addresses.Count > 0)
        {
            if (_dns.Count >= DnsCacheEntries)
            {
                _dns.Clear();
            }

            _dns[host] = new CachedAddresses(addresses, DateTime.UtcNow.AddSeconds(DnsCacheSeconds));
        }

        return addresses;
    }

    private async Task RelayUntilDoneAsync(
        long id,
        string host,
        int port,
        TunnelCounters counters,
        Task up,
        Task down,
        LiveTunnel tunnel,
        CancellationTokenSource tunnelCts,
        CancellationToken ct)
    {
        var all = Task.WhenAll(up, down);
        try
        {
            while (!all.IsCompleted)
            {
                var delay = Task.Delay(IdleSweepMs, ct);
                var finished = await Task.WhenAny(all, delay).ConfigureAwait(false);
                if (finished == all)
                {
                    break;
                }

                ct.ThrowIfCancellationRequested();
                var idle = Environment.TickCount64 - Interlocked.Read(ref counters.LastActivityTicks);
                if (idle >= IdleTimeoutMs)
                {
                    _log.Info($"Proxy #{id} tunnel {host}:{port} idle for {idle / 1000} s, closing");
                    break;
                }
            }
        }
        catch (OperationCanceledException)
        {
            // Proxy shutdown: the tunnels are closed below.
        }
        finally
        {
            Abort(tunnelCts);
            tunnel.Close();
            await SwallowAsync(all).ConfigureAwait(false);
        }
    }

    private static void Abort(CancellationTokenSource cts)
    {
        try
        {
            cts.Cancel();
        }
        catch (ObjectDisposedException)
        {
            // ignored
        }
    }

    private static void TryShutdownSend(Socket socket)
    {
        try
        {
            socket.Shutdown(SocketShutdown.Send);
        }
        catch (SocketException)
        {
            // The peer is already gone.
        }
        catch (ObjectDisposedException)
        {
            // ignored
        }
    }

    private static async Task PumpAsync(
        Socket from,
        Socket to,
        TunnelCounters counters,
        bool toUpstream,
        CancellationTokenSource tunnelCts)
    {
        var token = tunnelCts.Token;
        var buffer = ArrayPool<byte>.Shared.Rent(BufferSize);
        try
        {
            while (!token.IsCancellationRequested)
            {
                int read;
                try
                {
                    read = await from.ReceiveAsync(buffer.AsMemory(0, BufferSize), SocketFlags.None, token)
                        .ConfigureAwait(false);
                }
                catch (OperationCanceledException)
                {
                    break;
                }
                catch (SocketException)
                {
                    Abort(tunnelCts);
                    break;
                }
                catch (ObjectDisposedException)
                {
                    break;
                }

                if (read <= 0)
                {
                    // Graceful EOF: pass the FIN on to the peer only. The opposite
                    // direction stays open until it finishes on its own or goes idle.
                    TryShutdownSend(to);
                    break;
                }

                Interlocked.Exchange(ref counters.LastActivityTicks, Environment.TickCount64);
                if (toUpstream)
                {
                    Interlocked.Add(ref counters.UpstreamBytes, read);
                }
                else
                {
                    Interlocked.Add(ref counters.DownstreamBytes, read);
                }

                try
                {
                    await SendAllAsync(to, buffer.AsMemory(0, read), token).ConfigureAwait(false);
                }
                catch (OperationCanceledException)
                {
                    break;
                }
                catch (Exception ex) when (ex is SocketException or ObjectDisposedException or IOException)
                {
                    Abort(tunnelCts);
                    break;
                }

                Interlocked.Exchange(ref counters.LastActivityTicks, Environment.TickCount64);
            }
        }
        finally
        {
            ArrayPool<byte>.Shared.Return(buffer);
        }
    }

    private static async Task SendAllAsync(Socket socket, ReadOnlyMemory<byte> data, CancellationToken ct)
    {
        while (data.Length > 0)
        {
            var sent = await socket.SendAsync(data, SocketFlags.None, ct).ConfigureAwait(false);
            if (sent <= 0)
            {
                throw new IOException("socket send returned 0 bytes");
            }

            data = data[Math.Min(sent, data.Length)..];
        }
    }

    private static async Task SendTextAsync(
        Socket socket,
        int code,
        string reason,
        string body,
        CancellationToken ct)
    {
        var payload = Encoding.UTF8.GetBytes(body);
        var head = Encoding.ASCII.GetBytes(
            $"HTTP/1.1 {code} {reason}\r\n" +
            "Content-Type: text/plain; charset=utf-8\r\n" +
            $"Content-Length: {payload.Length}\r\n" +
            "Connection: close\r\n\r\n");

        var response = new byte[head.Length + payload.Length];
        Buffer.BlockCopy(head, 0, response, 0, head.Length);
        Buffer.BlockCopy(payload, 0, response, head.Length, payload.Length);

        try
        {
            await SendAllAsync(socket, response, ct).ConfigureAwait(false);
        }
        catch (Exception ex) when (ex is SocketException or IOException or ObjectDisposedException)
        {
            // The client is gone; nothing to do.
        }
    }

    private static async Task SwallowAsync(Task task)
    {
        try
        {
            await task.ConfigureAwait(false);
        }
        catch
        {
            // A closed socket is expected once the other direction finished.
        }
    }

    private static async Task<ProxyRequest?> ReadRequestAsync(Socket socket, CancellationToken ct)
    {
        var buffer = new byte[8192];
        using var head = new MemoryStream();

        while (head.Length < MaxHeaderBytes)
        {
            var read = await socket.ReceiveAsync(buffer.AsMemory(), SocketFlags.None, ct).ConfigureAwait(false);
            if (read <= 0)
            {
                return null;
            }

            head.Write(buffer, 0, read);
            var data = head.GetBuffer();
            var length = (int)head.Length;
            var end = FindHeaderEnd(data, length);
            if (end < 0)
            {
                continue;
            }

            var headerLength = end + 4;
            var headerText = Encoding.Latin1.GetString(data, 0, headerLength);
            var leftover = new byte[length - headerLength];
            if (leftover.Length > 0)
            {
                Buffer.BlockCopy(data, headerLength, leftover, 0, leftover.Length);
            }

            return ParseRequest(headerText, leftover);
        }

        return null;
    }

    private static int FindHeaderEnd(byte[] data, int length)
    {
        for (var i = 0; i + 3 < length; i++)
        {
            if (data[i] == (byte)'\r' && data[i + 1] == (byte)'\n'
                && data[i + 2] == (byte)'\r' && data[i + 3] == (byte)'\n')
            {
                return i;
            }
        }

        return -1;
    }

    private static ProxyRequest? ParseRequest(string headerText, byte[] leftover)
    {
        var firstLineEnd = headerText.IndexOf("\r\n", StringComparison.Ordinal);
        if (firstLineEnd <= 0)
        {
            return null;
        }

        var firstLine = headerText[..firstLineEnd];
        var parts = firstLine.Split(' ', StringSplitOptions.RemoveEmptyEntries);
        if (parts.Length < 3 || !parts[2].StartsWith("HTTP/", StringComparison.OrdinalIgnoreCase))
        {
            return null;
        }

        var method = parts[0].ToUpperInvariant();
        var target = parts[1];

        if (method != "CONNECT")
        {
            return new ProxyRequest(method, target, "", 0, leftover, headerText);
        }

        if (!TryParseAuthority(target, 443, out var host, out var port))
        {
            return null;
        }

        return new ProxyRequest(method, target, host, port, leftover, headerText);
    }

    private static bool TryParseAuthority(string authority, int defaultPort, out string host, out int port)
    {
        host = "";
        port = defaultPort;

        if (string.IsNullOrWhiteSpace(authority))
        {
            return false;
        }

        // IPv6 literals are not supported: the outbound socket is IPv4 only.
        if (authority.Length > 1 && authority[0] == '[')
        {
            return false;
        }

        var colon = authority.LastIndexOf(':');
        if (colon > 0)
        {
            host = authority[..colon];
            if (!int.TryParse(authority[(colon + 1)..], out port) || port is < 1 or > 65535)
            {
                return false;
            }
        }
        else
        {
            host = authority;
        }

        return host.Length > 0 && !host.Contains(' ');
    }

    private static string SanitizeTarget(string target)
    {
        // Never log headers or payloads; only the shape of an unexpected target line.
        return target.Length <= 120 ? target : target[..120] + "?";
    }

    public void Dispose()
    {
        if (_disposed)
        {
            return;
        }

        _disposed = true;
        Stop();
    }

    private sealed record ProxyRequest(
        string Method,
        string Target,
        string Host,
        int Port,
        byte[] Leftover,
        string HeaderText);

    private sealed record Outbound(Socket Socket, int LocalPort, string Ip);

    private sealed record CachedAddresses(IReadOnlyList<string> Addresses, DateTime ExpiresAt);

    private enum ConnectFailure
    {
        None,
        Timeout,
        Socket,
        Bind
    }

    private enum EndpointProbeStatus
    {
        Alive,
        Dead,
        Unavailable
    }

    private readonly record struct ProbeResult(EndpointProbeStatus Status, int FirstByteMs, string Reason);

    /// <summary>Per-IP liveness memory shared by every tunnel of this proxy.</summary>
    private sealed class EndpointHealth
    {
        public long DeadUntilTicks;
        public long LastGoodTicks;
        public int AvgFirstByteMs;
        public int Samples;
    }

    private sealed class TunnelCounters
    {
        public long UpstreamBytes;
        public long DownstreamBytes;
        public long LastActivityTicks = Environment.TickCount64;
    }

    private sealed class LiveTunnel(Socket client)
    {
        public Socket Client { get; } = client;

        public Socket? Upstream { get; set; }

        public void Close()
        {
            try
            {
                Upstream?.Dispose();
            }
            catch
            {
                // ignored
            }

            try
            {
                Client.Dispose();
            }
            catch
            {
                // ignored
            }
        }
    }

    /// <summary>
    /// Round-robin allocator over a fixed local port range. A released port rests for
    /// <see cref="CooldownMs"/> so a TCP 4-tuple in TIME_WAIT does not immediately collide
    /// with the next tunnel; a second pass ignores the cooldown when the range is busy.
    /// The cooldown is deliberately short: a bind collision is recoverable (the caller moves
    /// to the next port), while a long cooldown under churn produces false 502s (BUG-08).
    /// </summary>
    internal sealed class OutboundPortAllocator
    {
        private const int CooldownMs = 300;

        private readonly object _gate = new();
        private readonly bool[] _used;
        private readonly long[] _releasedAt;
        private readonly int _min;
        private int _next;

        public OutboundPortAllocator(int min, int max)
        {
            _min = min;
            _used = new bool[Math.Max(1, max - min + 1)];
            _releasedAt = new long[_used.Length];
        }

        public int Capacity => _used.Length;

        public int FreeCount
        {
            get
            {
                lock (_gate)
                {
                    var free = 0;
                    foreach (var used in _used)
                    {
                        if (!used)
                        {
                            free++;
                        }
                    }

                    return free;
                }
            }
        }

        public bool TryAcquire(out int port)
        {
            lock (_gate)
            {
                var now = Environment.TickCount64;
                for (var pass = 0; pass < 2; pass++)
                {
                    for (var i = 0; i < _used.Length; i++)
                    {
                        var index = (_next + i) % _used.Length;
                        if (_used[index])
                        {
                            continue;
                        }

                        if (pass == 0 && now - _releasedAt[index] < CooldownMs)
                        {
                            continue;
                        }

                        _used[index] = true;
                        _next = (index + 1) % _used.Length;
                        port = _min + index;
                        return true;
                    }
                }
            }

            port = 0;
            return false;
        }

        public void Release(int port)
        {
            var index = port - _min;
            if (index < 0 || index >= _used.Length)
            {
                return;
            }

            lock (_gate)
            {
                _used[index] = false;
                _releasedAt[index] = Environment.TickCount64;
            }
        }
    }
}
