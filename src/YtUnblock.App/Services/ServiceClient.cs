using System.IO.Pipes;
using System.Text;
using System.Text.Json;

namespace YtUnblock.App.Services;

/// <summary>Result of one IPC conversation with YtUnblockSvc.</summary>
public sealed record ServiceResult(
    bool Available,
    bool Ok,
    string State,
    int? Pid,
    string StrategyId,
    string Message,
    string StrategyArgs = "")
{
    public bool IsRunning => Available && string.Equals(State, "running", StringComparison.OrdinalIgnoreCase);

    public bool IsStarting => Available && string.Equals(State, "starting", StringComparison.OrdinalIgnoreCase);

    public bool IsStopped => Available && string.Equals(State, "stopped", StringComparison.OrdinalIgnoreCase);

    public bool IsError => Available && string.Equals(State, "error", StringComparison.OrdinalIgnoreCase);

    public bool IsConflict => Available && string.Equals(State, "conflict", StringComparison.OrdinalIgnoreCase);

    public static ServiceResult Unavailable(string message) =>
        new(false, false, "offline", null, "", message);
}

/// <summary>
/// Line-delimited JSON over \\.\pipe\YtUnblock.Svc.v1.
/// One request per connection; every request has a 2 s budget, long-running
/// start/stop operations are followed by status polling.
/// </summary>
public sealed class ServiceClient
{
    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        PropertyNameCaseInsensitive = true
    };

    private static readonly UTF8Encoding Utf8NoBom = new(encoderShouldEmitUTF8Identifier: false);
    private static readonly TimeSpan RequestTimeout = TimeSpan.FromSeconds(2);
    private static readonly TimeSpan ControlRequestTimeout = TimeSpan.FromSeconds(6);
    private const int PipeCacheMs = 2000;

    private readonly AppLogger _log;
    private readonly object _pipeCacheGate = new();
    private bool _pipeCacheValid;
    private bool _pipeCacheValue;
    private long _pipeCacheAt;

    public ServiceClient(AppLogger log)
    {
        _log = log;
    }

    public static string PipeName => "YtUnblock.Svc.v1";

    public Task<ServiceResult> PingAsync(CancellationToken ct = default) =>
        SendAsync(new { cmd = "ping" }, ct);

    public Task<ServiceResult> GetStatusAsync(CancellationToken ct = default) =>
        SendAsync(new { cmd = "status" }, ct);

    public async Task<ServiceResult> StartAsync(
        string strategyId,
        string strategyArgs,
        CancellationToken ct = default)
    {
        var first = await SendAsync(
            new { cmd = "start", strategyId, strategyArgs },
            ct,
            ControlRequestTimeout).ConfigureAwait(false);

        if (!first.Available || !first.IsStarting)
        {
            return first;
        }

        var deadline = DateTime.UtcNow.AddSeconds(25);
        var last = first;
        while (DateTime.UtcNow < deadline)
        {
            await Task.Delay(250, ct).ConfigureAwait(false);
            last = await GetStatusAsync(ct).ConfigureAwait(false);
            if (!last.Available || !last.IsStarting)
            {
                return last;
            }
        }

        return last with { Message = "Служба не завершила запуск за 25 секунд." };
    }

    public async Task<ServiceResult> StopAsync(CancellationToken ct = default)
    {
        // Stopping winws may wait up to 3 s for the process to exit, so the
        // stop command gets a longer budget than a status poll.
        var first = await SendAsync(new { cmd = "stop" }, ct, ControlRequestTimeout).ConfigureAwait(false);
        if (!first.Available || !first.IsRunning)
        {
            return first;
        }

        var deadline = DateTime.UtcNow.AddSeconds(10);
        var last = first;
        while (DateTime.UtcNow < deadline)
        {
            await Task.Delay(200, ct).ConfigureAwait(false);
            last = await GetStatusAsync(ct).ConfigureAwait(false);
            if (!last.Available || !last.IsRunning)
            {
                return last;
            }
        }

        return last with { Message = "Служба не остановила обход за 10 секунд." };
    }

    private async Task<ServiceResult> SendAsync(object request, CancellationToken ct, TimeSpan? timeout = null)
    {
        if (!PipeExistsCached())
        {
            return ServiceResult.Unavailable("Служба YtUnblock не установлена или остановлена.");
        }

        var effectiveTimeout = timeout ?? RequestTimeout;
        for (var attempt = 0; attempt < 2; attempt++)
        {
            try
            {
                return await SendOnceAsync(request, ct, effectiveTimeout).ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                throw;
            }
            catch (OperationCanceledException)
            {
                if (attempt == 1)
                {
                    return ServiceResult.Unavailable("Служба YtUnblock не отвечает.");
                }
            }
            catch (UnauthorizedAccessException ex)
            {
                _log.Warn($"IPC access denied: {ex.Message}");
                return ServiceResult.Unavailable(
                    "Служба YtUnblock отклонила подключение (ACL). Переустановите службу.");
            }
            catch (TimeoutException)
            {
                if (attempt == 1)
                {
                    return ServiceResult.Unavailable("Служба YtUnblock не отвечает.");
                }
            }
            catch (FileNotFoundException)
            {
                InvalidatePipeCache();
                if (attempt == 1)
                {
                    return ServiceResult.Unavailable("Служба YtUnblock не установлена.");
                }
            }
            catch (IOException ex)
            {
                InvalidatePipeCache();
                if (attempt == 1)
                {
                    _log.Warn($"IPC I/O failed: {ex.Message}");
                    return ServiceResult.Unavailable("Служба YtUnblock не установлена или остановлена.");
                }
            }
            catch (JsonException ex)
            {
                _log.Warn($"IPC response was not valid JSON: {ex.Message}");
                return ServiceResult.Unavailable("Служба YtUnblock вернула некорректный ответ.");
            }
            catch (Exception ex)
            {
                _log.Warn($"IPC request failed: {ex.GetType().Name}: {ex.Message}");
                if (attempt == 1)
                {
                    return ServiceResult.Unavailable("Не удалось связаться со службой YtUnblock.");
                }
            }

            try
            {
                await Task.Delay(150, ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                throw;
            }
        }

        return ServiceResult.Unavailable("Служба YtUnblock недоступна.");
    }

    /// <summary>
    /// Avoids a 2 s ConnectAsync wait on every app launch when the service is
    /// simply not installed. If enumeration is unavailable, let the connect
    /// attempt decide. The result is cached briefly so polling does not
    /// enumerate \\.\pipe\ on every request and recovers shortly after the
    /// service appears or disappears.
    /// </summary>
    private bool PipeExistsCached()
    {
        var now = Environment.TickCount64;
        lock (_pipeCacheGate)
        {
            if (_pipeCacheValid && now - _pipeCacheAt < PipeCacheMs)
            {
                return _pipeCacheValue;
            }
        }

        var exists = PipeExists();
        lock (_pipeCacheGate)
        {
            _pipeCacheValid = true;
            _pipeCacheValue = exists;
            _pipeCacheAt = now;
        }

        return exists;
    }

    private void InvalidatePipeCache()
    {
        lock (_pipeCacheGate)
        {
            _pipeCacheValid = false;
        }
    }

    private static bool PipeExists()
    {
        const string pipeRoot = @"\\.\pipe\";
        try
        {
            foreach (var path in Directory.EnumerateFiles(pipeRoot))
            {
                var name = path.StartsWith(pipeRoot, StringComparison.OrdinalIgnoreCase)
                    ? path[pipeRoot.Length..]
                    : Path.GetFileName(path);

                if (string.Equals(name, PipeName, StringComparison.OrdinalIgnoreCase))
                {
                    return true;
                }
            }

            return false;
        }
        catch
        {
            return true;
        }
    }

    private async Task<ServiceResult> SendOnceAsync(object request, CancellationToken ct, TimeSpan timeoutBudget)
    {
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
        timeout.CancelAfter(timeoutBudget);

        using var pipe = new NamedPipeClientStream(
            ".",
            PipeName,
            PipeDirection.InOut,
            PipeOptions.Asynchronous);

        var connectTimeoutMs = (int)Math.Clamp(timeoutBudget.TotalMilliseconds, 100, 2000);
        await pipe.ConnectAsync(connectTimeoutMs, timeout.Token).ConfigureAwait(false);

        using var writer = new StreamWriter(pipe, Utf8NoBom, 4096, leaveOpen: true)
        {
            AutoFlush = true,
            NewLine = "\n"
        };

        using var reader = new StreamReader(pipe, Utf8NoBom, detectEncodingFromByteOrderMarks: false, 4096, leaveOpen: true);

        var json = JsonSerializer.Serialize(request, JsonOptions);
        await writer.WriteLineAsync(json).ConfigureAwait(false);

        var line = await reader.ReadLineAsync(timeout.Token).ConfigureAwait(false);
        if (string.IsNullOrWhiteSpace(line))
        {
            return ServiceResult.Unavailable("Служба YtUnblock закрыла соединение без ответа.");
        }

        var response = JsonSerializer.Deserialize<ServiceResponseDto>(line, JsonOptions);
        if (response is null)
        {
            return ServiceResult.Unavailable("Служба YtUnblock вернула пустой ответ.");
        }

        return new ServiceResult(
            Available: true,
            Ok: response.Ok,
            State: string.IsNullOrWhiteSpace(response.State) ? "offline" : response.State,
            Pid: response.Pid,
            StrategyId: response.StrategyId ?? "",
            Message: response.Message ?? "",
            StrategyArgs: response.StrategyArgs ?? "");
    }

    private sealed class ServiceResponseDto
    {
        public bool Ok { get; set; }

        public string? State { get; set; }

        public int? Pid { get; set; }

        public string? StrategyId { get; set; }

        public string? StrategyArgs { get; set; }

        public string? Message { get; set; }
    }
}
