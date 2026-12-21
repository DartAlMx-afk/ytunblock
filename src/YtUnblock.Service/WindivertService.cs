using System.ComponentModel;
using System.Diagnostics;

namespace YtUnblock.Service;

/// <summary>
/// Preflight for the WinDivert kernel driver service (BUG-10).
/// winws creates the "windivert" service on first open, but a service that is marked for
/// deletion (a pending uninstall/update) answers every query with error 1072 and WinDivert
/// can no longer create it. Deleting the record lets the driver recreate it cleanly.
/// </summary>
public static class WindivertService
{
    private const string ServiceName = "windivert";

    private const int ErrorServiceDoesNotExist = 1060;
    private const int ErrorServiceMarkedForDelete = 1072;

    /// <summary>
    /// Queries the driver service and removes a stale "marked for delete" record.
    /// Never throws: a failed preflight must not block the bypass.
    /// </summary>
    public static void EnsureReady(ServiceLogger log)
    {
        var (code, _) = Query();

        switch (code)
        {
            case 0:
                // sc.exe output is OEM-encoded; the exit code is the portable signal.
                log.Info("windivert driver service present (sc query windivert: 0)");
                return;

            case ErrorServiceDoesNotExist:
                log.Info("windivert driver service is absent; WinDivert will create it on first open");
                return;

            case ErrorServiceMarkedForDelete:
                log.Warn(
                    "windivert driver service is marked for deletion (error 1072); " +
                    "deleting the stale record so WinDivert can recreate it");
                DeleteStaleRecord(log);
                return;

            default:
                log.Warn($"windivert preflight: sc query {ServiceName} returned {code} ({Describe(code)})");
                return;
        }
    }

    private static void DeleteStaleRecord(ServiceLogger log)
    {
        var (code, output) = RunSc($"delete {ServiceName}");
        if (code == 0)
        {
            log.Info("windivert stale service record deleted; WinDivert will create the service again");
        }
        else
        {
            log.Warn($"windivert: sc delete {ServiceName} returned {code} ({Describe(code)}) {Trim(output)}");
        }

        // The SCM finishes the deletion asynchronously; wait until the name is free so the
        // driver does not race the pending delete.
        for (var attempt = 0; attempt < 10; attempt++)
        {
            Thread.Sleep(200);
            var (queryCode, _) = Query();
            if (queryCode == ErrorServiceDoesNotExist || queryCode == 0)
            {
                log.Info($"windivert service name is free again (query {queryCode})");
                return;
            }
        }

        log.Warn("windivert service is still marked for deletion after 2 s; starting winws anyway");
    }

    private static (int Code, string Output) Query() => RunSc($"query {ServiceName}");

    private static (int Code, string Output) RunSc(string arguments)
    {
        var psi = new ProcessStartInfo("sc.exe", arguments)
        {
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            WorkingDirectory = Environment.SystemDirectory
        };

        try
        {
            using var process = new Process { StartInfo = psi };
            if (!process.Start())
            {
                return (-1, "sc.exe did not start");
            }

            var stdoutTask = process.StandardOutput.ReadToEndAsync(CancellationToken.None);
            var stderrTask = process.StandardError.ReadToEndAsync(CancellationToken.None);

            if (!process.WaitForExit(5000))
            {
                try
                {
                    process.Kill(entireProcessTree: true);
                }
                catch
                {
                    // ignored
                }

                try
                {
                    process.WaitForExit(2000);
                }
                catch
                {
                    // ignored
                }

                // After the kill the pipe readers must finish before we return so
                // no async read is left running against a disposed process.
                try
                {
                    Task.WhenAll(stdoutTask, stderrTask)
                        .Wait(TimeSpan.FromSeconds(2));
                }
                catch
                {
                    // ignored
                }

                return (-1, "sc.exe timed out after 5 s");
            }

            var text = string.Join(" ", new[] { stdoutTask.GetAwaiter().GetResult(), stderrTask.GetAwaiter().GetResult() }
                .Where(line => !string.IsNullOrWhiteSpace(line)));
            return (process.ExitCode, text);
        }
        catch (Win32Exception ex)
        {
            return (-1, $"sc.exe failed: {ex.Message}");
        }
        catch (Exception ex)
        {
            return (-1, $"sc.exe failed: {ex.GetType().Name}: {ex.Message}");
        }
    }

    private static string Describe(int code) => code switch
    {
        ErrorServiceDoesNotExist => "service does not exist",
        ErrorServiceMarkedForDelete => "service marked for deletion",
        5 => "access denied",
        _ => "see winerror.h"
    };

    private static string Trim(string text)
    {
        text = text.Replace("\r", " ").Replace("\n", " ").Trim();
        return text.Length <= 200 ? text : text[..200] + "...";
    }
}
