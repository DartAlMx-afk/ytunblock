using System.ServiceProcess;

namespace YtUnblock.Service;

internal static class Program
{
    private static void Main()
    {
        var args = Environment.GetCommandLineArgs().Skip(1).ToArray();
        var logger = new ServiceLogger(ServicePaths.LogsDir);
        logger.Info($"=== YtUnblock.Service starting (args: {string.Join(' ', args)}) ===");

        var store = new ServiceSettingsStore(ServicePaths.SettingsFile, logger);
        var settings = store.Load();
        var sidOverride = ReadOption(args, "--sid");
        var sid = !string.IsNullOrWhiteSpace(sidOverride) ? sidOverride : settings.AllowedSid;
        if (!string.IsNullOrWhiteSpace(sidOverride))
        {
            logger.Info($"IPC SID from command line override (--sid): {sidOverride}");
        }
        else
        {
            logger.Info($"IPC SID from service-settings.json (allowedSid): {(string.IsNullOrWhiteSpace(sid) ? "<empty>" : sid)}");
        }

        if (string.IsNullOrWhiteSpace(sid))
        {
            logger.Warn("allowedSid is empty: the IPC pipe will not grant access to a standard user.");
        }

        var host = new BypassHost(settings, logger);
        using var pipe = new PipeServer(host, logger, sid);

        if (args.Any(a => string.Equals(a, "--console", StringComparison.OrdinalIgnoreCase)))
        {
            RunConsole(host, pipe, logger);
            return;
        }

        try
        {
            ServiceBase.Run(new YtUnblockWindowsService(host, pipe, logger));
        }
        finally
        {
            host.Dispose();
        }
    }

    /// <summary>Debug helper: dotnet YtUnblock.Service.dll --console [--sid S-1-5-...]</summary>
    private static void RunConsole(BypassHost host, PipeServer pipe, ServiceLogger logger)
    {
        logger.Info("Console mode");
        using var lifetime = new CancellationTokenSource();
        Console.CancelKeyPress += (_, e) =>
        {
            e.Cancel = true;
            lifetime.Cancel();
        };

        pipe.Start(lifetime.Token);
        host.StartServiceAsync(lifetime.Token).GetAwaiter().GetResult();

        var snapshot = host.Snapshot();
        Console.WriteLine($"YtUnblock.Service console mode. state={snapshot.StateText} pid={snapshot.Pid} {snapshot.Message}");
        Console.WriteLine("Press Ctrl+C to stop.");

        try
        {
            Task.Delay(Timeout.Infinite, lifetime.Token).GetAwaiter().GetResult();
        }
        catch (OperationCanceledException)
        {
            // normal shutdown
        }

        try
        {
            pipe.Stop();
            host.StopAsync(CancellationToken.None).GetAwaiter().GetResult();
        }
        finally
        {
            host.Dispose();
            logger.Info("Console mode stopped");
        }
    }

    private static string? ReadOption(string[] args, string name)
    {
        for (var i = 0; i < args.Length; i++)
        {
            if (string.Equals(args[i], name, StringComparison.OrdinalIgnoreCase))
            {
                return i + 1 < args.Length ? args[i + 1] : null;
            }

            if (args[i].StartsWith(name + "=", StringComparison.OrdinalIgnoreCase))
            {
                return args[i][(name.Length + 1)..];
            }
        }

        return null;
    }
}
