using System.ServiceProcess;

namespace YtUnblock.Service;

internal sealed class YtUnblockWindowsService : ServiceBase
{
    private readonly BypassHost _host;
    private readonly PipeServer _pipe;
    private readonly ServiceLogger _log;
    private readonly CancellationTokenSource _lifetime = new();
    private int _stopped;

    public YtUnblockWindowsService(BypassHost host, PipeServer pipe, ServiceLogger log)
    {
        _host = host;
        _pipe = pipe;
        _log = log;

        ServiceName = "YtUnblockSvc";
        CanStop = true;
        CanShutdown = true;
        CanPauseAndContinue = false;
        AutoLog = false;
    }

    protected override void OnStart(string[] args)
    {
        RequestAdditionalTime(20_000);
        _log.Info("SCM start requested");

        try
        {
            _pipe.Start(_lifetime.Token);
            _host.StartServiceAsync(_lifetime.Token).GetAwaiter().GetResult();
        }
        catch (Exception ex)
        {
            _log.Error("Service start failed", ex);
            Shutdown("failed start");
            throw;
        }

        _log.Info("SCM start completed");
    }

    protected override void OnStop()
    {
        Shutdown("stop");
    }

    protected override void OnShutdown()
    {
        Shutdown("shutdown");
    }

    private void Shutdown(string reason)
    {
        if (Interlocked.Exchange(ref _stopped, 1) != 0)
        {
            return;
        }

        _log.Info($"SCM {reason} requested");

        try
        {
            _lifetime.Cancel();
        }
        catch
        {
            // ignored
        }

        try
        {
            _pipe.Stop();
        }
        catch (Exception ex)
        {
            _log.Warn($"Pipe shutdown failed: {ex.GetType().Name}: {ex.Message}");
        }

        try
        {
            _host.StopAsync(CancellationToken.None).GetAwaiter().GetResult();
        }
        catch (Exception ex)
        {
            _log.Error("winws shutdown failed", ex);
        }
        finally
        {
            _host.Dispose();
        }

        _log.Info("Service stopped");
    }
}
