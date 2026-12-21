using System.Collections.Concurrent;
using System.IO.Pipes;
using System.Security.AccessControl;
using System.Security.Principal;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace YtUnblock.Service;

public sealed class PipeRequest
{
    public string? Cmd { get; set; }

    public string? StrategyId { get; set; }

    public string? StrategyArgs { get; set; }
}

public sealed class PipeResponse
{
    public bool Ok { get; set; }

    public string State { get; set; } = "stopped";

    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public int? Pid { get; set; }

    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? Message { get; set; }

    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? StrategyId { get; set; }

    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? StrategyArgs { get; set; }
}

/// <summary>
/// Concurrent named-pipe server. One JSON line in, one JSON line out; requests are
/// bounded to 16 KB and handled on separate pipe instances so one slow client
/// cannot block the others.
/// The DACL grants access only to SYSTEM, Administrators and the SID that
/// installed the service; network and anonymous logons are denied.
/// </summary>
public sealed class PipeServer : IDisposable
{
    private const int MaxPipeInstances = 8;
    private const int MaxRequestBytes = 16 * 1024;
    private const int RequestReadTimeoutMs = 10_000;
    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        PropertyNameCaseInsensitive = true
    };

    private static readonly UTF8Encoding Utf8NoBom = new(encoderShouldEmitUTF8Identifier: false);

    private readonly BypassHost _host;
    private readonly ServiceLogger _log;
    private readonly SecurityIdentifier? _userSid;
    private readonly object _sync = new();
    private readonly CancellationTokenSource _stop = new();
    private readonly ConcurrentDictionary<NamedPipeServerStream, byte> _clients = new();

    private Task? _loop;
    private CancellationTokenSource? _runCts;
    private NamedPipeServerStream? _current;
    private bool _disposed;

    public PipeServer(BypassHost host, ServiceLogger log, string? userSid)
    {
        _host = host;
        _log = log;
        _userSid = ParseUserSid(userSid, log);
    }

    public void Start(CancellationToken lifetime)
    {
        if (_loop is not null)
        {
            return;
        }

        _runCts = CancellationTokenSource.CreateLinkedTokenSource(lifetime, _stop.Token);
        var token = _runCts.Token;
        _loop = Task.Run(() => LoopAsync(token), CancellationToken.None);
        _log.Info($"IPC pipe server started: {ServicePaths.PipePath}");
    }

    public void Stop()
    {
        try
        {
            _stop.Cancel();
        }
        catch (ObjectDisposedException)
        {
            // ignored
        }

        lock (_sync)
        {
            try
            {
                _current?.Dispose();
            }
            catch
            {
                // ignored
            }

            _current = null;
        }

        foreach (var client in _clients.Keys)
        {
            if (_clients.TryRemove(client, out _))
            {
                try
                {
                    client.Dispose();
                }
                catch
                {
                    // ignored
                }
            }
        }

        try
        {
            _loop?.Wait(TimeSpan.FromSeconds(3));
        }
        catch
        {
            // ignored
        }
    }

    private async Task LoopAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            NamedPipeServerStream? server = null;
            try
            {
                server = CreateServer();
                lock (_sync)
                {
                    _current = server;
                }

                await server.WaitForConnectionAsync(ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                DisposeServer(server);
                break;
            }
            catch (ObjectDisposedException) when (ct.IsCancellationRequested)
            {
                DisposeServer(server);
                break;
            }
            catch (Exception ex)
            {
                DisposeServer(server);
                if (ct.IsCancellationRequested)
                {
                    break;
                }

                // All pipe instances busy or a transient OS error: retry shortly.
                _log.Warn($"IPC accept failed: {ex.GetType().Name}: {ex.Message}");
                try
                {
                    await Task.Delay(200, ct).ConfigureAwait(false);
                }
                catch (OperationCanceledException)
                {
                    break;
                }

                continue;
            }
            finally
            {
                lock (_sync)
                {
                    if (ReferenceEquals(_current, server))
                    {
                        _current = null;
                    }
                }
            }

            var connected = server!;
            _clients[connected] = 0;
            _ = Task.Run(
                async () =>
                {
                    try
                    {
                        await HandleClientAsync(connected, ct).ConfigureAwait(false);
                    }
                    finally
                    {
                        if (_clients.TryRemove(connected, out _))
                        {
                            DisposeServer(connected);
                        }
                    }
                },
                CancellationToken.None);
        }

        _log.Info("IPC pipe server stopped");
    }

    private static void DisposeServer(NamedPipeServerStream? server)
    {
        if (server is null)
        {
            return;
        }

        try
        {
            server.Dispose();
        }
        catch
        {
            // ignored
        }
    }

    private NamedPipeServerStream CreateServer()
    {
        var security = new PipeSecurity();

        security.AddAccessRule(new PipeAccessRule(
            new SecurityIdentifier(WellKnownSidType.LocalSystemSid, null),
            PipeAccessRights.FullControl,
            AccessControlType.Allow));

        security.AddAccessRule(new PipeAccessRule(
            new SecurityIdentifier(WellKnownSidType.BuiltinAdministratorsSid, null),
            PipeAccessRights.FullControl,
            AccessControlType.Allow));

        if (_userSid is not null)
        {
            security.AddAccessRule(new PipeAccessRule(
                _userSid,
                PipeAccessRights.ReadWrite,
                AccessControlType.Allow));
        }

        // Belt and braces: named pipes are local, but never serve SMB clients.
        security.AddAccessRule(new PipeAccessRule(
            new SecurityIdentifier(WellKnownSidType.NetworkSid, null),
            PipeAccessRights.FullControl,
            AccessControlType.Deny));

        security.AddAccessRule(new PipeAccessRule(
            new SecurityIdentifier(WellKnownSidType.AnonymousSid, null),
            PipeAccessRights.FullControl,
            AccessControlType.Deny));

        return NamedPipeServerStreamAcl.Create(
            ServicePaths.PipeName,
            PipeDirection.InOut,
            maxNumberOfServerInstances: MaxPipeInstances,
            PipeTransmissionMode.Byte,
            PipeOptions.Asynchronous,
            inBufferSize: 4096,
            outBufferSize: 4096,
            pipeSecurity: security);
    }

    private async Task HandleClientAsync(NamedPipeServerStream server, CancellationToken ct)
    {
        try
        {
            try
            {
                _log.Info($"IPC client connected: {server.GetImpersonationUserName()}");
            }
            catch
            {
                _log.Info("IPC client connected");
            }

            using var writer = new StreamWriter(server, Utf8NoBom, 4096, leaveOpen: true) { AutoFlush = true, NewLine = "\n" };

            using var readTimeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
            readTimeout.CancelAfter(TimeSpan.FromMilliseconds(RequestReadTimeoutMs));

            string? line;
            var tooLong = false;
            try
            {
                (tooLong, line) = await ReadLineBoundedAsync(server, MaxRequestBytes, readTimeout.Token)
                    .ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (!ct.IsCancellationRequested)
            {
                return;
            }

            if (tooLong)
            {
                await writer.WriteLineAsync(JsonSerializer.Serialize(ErrorResponse("Слишком длинный запрос."), JsonOptions))
                    .ConfigureAwait(false);
                return;
            }

            if (line is null)
            {
                return;
            }

            var response = await ExecuteAsync(line, ct).ConfigureAwait(false);
            await writer.WriteLineAsync(JsonSerializer.Serialize(response, JsonOptions)).ConfigureAwait(false);
        }
        catch (Exception) when (ct.IsCancellationRequested)
        {
            // Server is shutting down and the pipe was disposed.
        }
        catch (Exception ex) when (ex is not OperationCanceledException)
        {
            _log.Warn($"IPC client handling failed: {ex.GetType().Name}: {ex.Message}");
        }
    }

    /// <summary>
    /// Reads one UTF-8 line without letting a client grow memory: at most
    /// <paramref name="maxBytes"/> bytes are buffered before the request is rejected.
    /// </summary>
    private static async Task<(bool TooLong, string? Line)> ReadLineBoundedAsync(
        Stream stream,
        int maxBytes,
        CancellationToken ct)
    {
        var buffer = new byte[1024];
        using var collected = new MemoryStream(256);

        while (true)
        {
            var read = await stream.ReadAsync(buffer.AsMemory(), ct).ConfigureAwait(false);
            if (read <= 0)
            {
                if (collected.Length == 0)
                {
                    return (false, null);
                }

                var tail = Encoding.UTF8.GetString(collected.GetBuffer(), 0, (int)collected.Length);
                return (false, tail.TrimEnd('\r'));
            }

            var newline = Array.IndexOf(buffer, (byte)'\n', 0, read);
            var take = newline >= 0 ? newline : read;
            if (collected.Length + take > maxBytes)
            {
                return (true, null);
            }

            collected.Write(buffer, 0, take);
            if (newline >= 0)
            {
                var line = Encoding.UTF8.GetString(collected.GetBuffer(), 0, (int)collected.Length);
                return (false, line.TrimEnd('\r'));
            }
        }
    }

    private async Task<PipeResponse> ExecuteAsync(string line, CancellationToken ct)
    {
        PipeRequest? request;
        try
        {
            request = JsonSerializer.Deserialize<PipeRequest>(line, JsonOptions);
        }
        catch (JsonException ex)
        {
            _log.Warn($"Malformed IPC request: {ex.Message}");
            return ErrorResponse("Некорректный JSON.");
        }

        if (request is null || string.IsNullOrWhiteSpace(request.Cmd))
        {
            return ErrorResponse("Не указана команда.");
        }

        var cmd = request.Cmd.Trim().ToLowerInvariant();
        _log.Info($"IPC command: {cmd}");

        switch (cmd)
        {
            case "ping":
            {
                var snapshot = _host.Snapshot();
                return FromSnapshot(true, snapshot, "Служба доступна.");
            }

            case "status":
            {
                var snapshot = _host.Snapshot();
                return FromSnapshot(true, snapshot, snapshot.Message);
            }

            case "start":
            {
                if (request.StrategyArgs is { Length: > 4096 })
                {
                    return ErrorResponse("Аргументы стратегии слишком длинные.");
                }

                var snapshot = await _host.RequestStartAsync(request.StrategyId, request.StrategyArgs, ct)
                    .ConfigureAwait(false);
                return FromSnapshot(true, snapshot, snapshot.Message);
            }

            case "stop":
            {
                var snapshot = await _host.StopAsync(ct).ConfigureAwait(false);
                return FromSnapshot(true, snapshot, snapshot.Message);
            }

            default:
                return ErrorResponse($"Неизвестная команда: {cmd}");
        }
    }

    private PipeResponse FromSnapshot(bool ok, BypassSnapshot snapshot, string message) => new()
    {
        Ok = ok,
        State = snapshot.StateText,
        Pid = snapshot.Pid > 0 ? snapshot.Pid : null,
        Message = message,
        StrategyId = string.IsNullOrWhiteSpace(snapshot.StrategyId) ? null : snapshot.StrategyId,
        StrategyArgs = string.IsNullOrWhiteSpace(snapshot.StrategyArgs) ? null : snapshot.StrategyArgs
    };

    private PipeResponse ErrorResponse(string message)
    {
        var snapshot = _host.Snapshot();
        return new PipeResponse
        {
            Ok = false,
            State = snapshot.StateText,
            Pid = snapshot.Pid > 0 ? snapshot.Pid : null,
            Message = message,
            StrategyId = string.IsNullOrWhiteSpace(snapshot.StrategyId) ? null : snapshot.StrategyId,
            StrategyArgs = string.IsNullOrWhiteSpace(snapshot.StrategyArgs) ? null : snapshot.StrategyArgs
        };
    }

    private static SecurityIdentifier? ParseUserSid(string? text, ServiceLogger log)
    {
        if (string.IsNullOrWhiteSpace(text))
        {
            log.Warn("No installer SID was supplied. Only SYSTEM and Administrators can use the IPC pipe.");
            return null;
        }

        try
        {
            var sid = new SecurityIdentifier(text.Trim());
            if (sid.IsWellKnown(WellKnownSidType.WorldSid)
                || sid.IsWellKnown(WellKnownSidType.AnonymousSid)
                || sid.IsWellKnown(WellKnownSidType.NetworkSid)
                || sid.IsWellKnown(WellKnownSidType.AuthenticatedUserSid)
                || sid.IsWellKnown(WellKnownSidType.BuiltinUsersSid)
                || sid.IsWellKnown(WellKnownSidType.BuiltinGuestsSid))
            {
                log.Error($"Refusing to grant pipe access to broad SID {sid.Value}; only SYSTEM and Administrators remain.");
                return null;
            }

            log.Info($"IPC pipe ACL allows user SID {sid.Value}");
            return sid;
        }
        catch (Exception ex)
        {
            log.Error($"Invalid installer SID '{text}': {ex.Message}. Only SYSTEM and Administrators can use the pipe.");
            return null;
        }
    }

    public void Dispose()
    {
        if (_disposed)
        {
            return;
        }

        _disposed = true;
        Stop();
        _stop.Dispose();
        _runCts?.Dispose();
        _runCts = null;
    }
}
