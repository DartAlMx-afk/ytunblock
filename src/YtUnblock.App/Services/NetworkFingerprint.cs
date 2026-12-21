using System.Diagnostics;
using System.Globalization;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;

namespace YtUnblock.App.Services;

/// <summary>Stable identity of the current network: gateway MAC + Wi-Fi SSID.</summary>
public sealed record NetworkIdentity(string Fingerprint, string Label, string Gateway, string Ssid, string Mac);

/// <summary>
/// Read-only network identification used to key autotune profiles.
/// Nothing here changes adapters, DNS or routes: the gateway is read from
/// NetworkInterface, its MAC from the ARP cache (SendARP) and the SSID from
/// <c>netsh wlan show interfaces</c>.
/// </summary>
public static class NetworkFingerprint
{
    private const int SsidTimeoutMs = 1500;
    private const long SsidCacheMs = 2000;

    private static readonly Lazy<NetworkIdentity> Cached = new(Build);
    private static readonly object SsidGate = new();
    private static string? _ssidCache;
    private static string _ssidCacheInterface = "";
    private static long _ssidCacheAt;

    public static NetworkIdentity Get() => Cached.Value;

    /// <summary>
    /// Reads the network again (monitoring uses this to notice a Wi-Fi change).
    /// The cached value is intentionally not updated: callers own the comparison.
    /// </summary>
    public static NetworkIdentity GetFresh() => Build();

    /// <summary>Async variant for callers that can await the bounded netsh probe.</summary>
    public static async Task<NetworkIdentity> GetFreshAsync(CancellationToken ct = default)
    {
        var (interfaceName, gateway) = FindDefaultGateway();
        var mac = ReadGatewayMac(gateway);
        var ssid = await ReadSsidAsync(interfaceName, ct).ConfigureAwait(false);
        return Compose(interfaceName, gateway, mac, ssid);
    }

    private static NetworkIdentity Build()
    {
        var (interfaceName, gateway) = FindDefaultGateway();
        var mac = ReadGatewayMac(gateway);
        var ssid = ReadSsid(interfaceName);
        return Compose(interfaceName, gateway, mac, ssid);
    }

    private static NetworkIdentity Compose(string interfaceName, string gateway, string mac, string? ssid)
    {
        var label = !string.IsNullOrWhiteSpace(ssid)
            ? ssid!
            : (!string.IsNullOrWhiteSpace(interfaceName) ? interfaceName : "сеть");

        // MAC and SSID are enough to tell home Wi-Fi from a hotspot; the gateway
        // address keeps two different subnets on the same router apart.
        var raw = $"{mac}|{ssid}|{gateway}";
        var hash = SHA256.HashData(Encoding.UTF8.GetBytes(raw));
        var fingerprint = Convert.ToHexString(hash)[..16].ToLowerInvariant();

        return new NetworkIdentity(fingerprint, label, gateway, ssid ?? "", mac);
    }

    private static (string InterfaceName, string Gateway) FindDefaultGateway()
    {
        try
        {
            foreach (var candidate in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (candidate.OperationalStatus != OperationalStatus.Up)
                {
                    continue;
                }

                if (candidate.NetworkInterfaceType is NetworkInterfaceType.Loopback
                    or NetworkInterfaceType.Tunnel)
                {
                    continue;
                }

                var properties = candidate.GetIPProperties();
                foreach (var address in properties.GatewayAddresses)
                {
                    var ip = address.Address;
                    if (ip is null || ip.Equals(IPAddress.Any) || ip.Equals(IPAddress.IPv6Any))
                    {
                        continue;
                    }

                    if (ip.AddressFamily == AddressFamily.InterNetwork)
                    {
                        return (candidate.Name, ip.ToString());
                    }
                }
            }

            foreach (var candidate in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (candidate.OperationalStatus != OperationalStatus.Up
                    || candidate.NetworkInterfaceType == NetworkInterfaceType.Loopback)
                {
                    continue;
                }

                var gateway = candidate.GetIPProperties().GatewayAddresses
                    .Select(a => a.Address)
                    .FirstOrDefault(a => a is not null && a.AddressFamily == AddressFamily.InterNetwork);

                if (gateway is not null)
                {
                    return (candidate.Name, gateway.ToString());
                }
            }
        }
        catch
        {
            // A network fingerprint is a convenience, never a startup blocker.
        }

        return ("", "");
    }

    private static string ReadGatewayMac(string gateway)
    {
        if (!IPAddress.TryParse(gateway, out var address)
            || address.AddressFamily != AddressFamily.InterNetwork)
        {
            return "";
        }

        try
        {
            var bytes = address.GetAddressBytes();
            var destination = BitConverter.ToUInt32(bytes, 0);
            var mac = new byte[6];
            var length = (uint)mac.Length;

            if (SendARP(destination, 0, mac, ref length) != 0 || length < 6)
            {
                return "";
            }

            return string.Join(':', mac.Take(6).Select(b => b.ToString("x2", CultureInfo.InvariantCulture)));
        }
        catch
        {
            return "";
        }
    }

    private static string? ReadSsid(string interfaceName)
    {
        try
        {
            return ReadSsidAsync(interfaceName, CancellationToken.None).GetAwaiter().GetResult();
        }
        catch
        {
            return null;
        }
    }

    private static async Task<string?> ReadSsidAsync(string interfaceName, CancellationToken ct)
    {
        var now = Environment.TickCount64;
        lock (SsidGate)
        {
            if (now - _ssidCacheAt < SsidCacheMs
                && string.Equals(_ssidCacheInterface, interfaceName, StringComparison.Ordinal))
            {
                return _ssidCache;
            }
        }

        string? result = null;
        if (HasWirelessAdapter())
        {
            try
            {
                var psi = new ProcessStartInfo("netsh", "wlan show interfaces")
                {
                    UseShellExecute = false,
                    CreateNoWindow = true,
                    RedirectStandardOutput = true,
                    RedirectStandardError = true
                };

                using var process = Process.Start(psi);
                if (process is not null)
                {
                    // Drain both pipes concurrently so the timeout below is real:
                    // ReadToEnd before WaitForExit would block until the child exits.
                    var stdoutTask = process.StandardOutput.ReadToEndAsync(CancellationToken.None);
                    var stderrTask = process.StandardError.ReadToEndAsync(CancellationToken.None);

                    using var timeoutCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                    timeoutCts.CancelAfter(SsidTimeoutMs);

                    var exited = false;
                    try
                    {
                        await process.WaitForExitAsync(timeoutCts.Token).ConfigureAwait(false);
                        exited = true;
                    }
                    catch (OperationCanceledException)
                    {
                        try
                        {
                            if (!process.HasExited)
                            {
                                process.Kill(entireProcessTree: true);
                            }
                        }
                        catch
                        {
                            // ignored
                        }

                        try
                        {
                            process.WaitForExit(500);
                        }
                        catch
                        {
                            // ignored
                        }

                        try
                        {
                            await Task.WhenAll(stdoutTask, stderrTask)
                                .WaitAsync(TimeSpan.FromMilliseconds(500))
                                .ConfigureAwait(false);
                        }
                        catch
                        {
                            // ignored
                        }

                        if (ct.IsCancellationRequested)
                        {
                            throw;
                        }
                    }

                    if (exited)
                    {
                        var output = await stdoutTask.ConfigureAwait(false);
                        _ = await stderrTask.ConfigureAwait(false);

                        // "SSID" is not localised; BSSID is deliberately not matched.
                        var match = Regex.Match(output, @"(?im)^\s*SSID\s*:\s*(?<ssid>.+?)\s*$");
                        result = match.Success ? match.Groups["ssid"].Value.Trim() : null;
                    }
                }
            }
            catch (OperationCanceledException)
            {
                throw;
            }
            catch
            {
                result = null;
            }
        }

        lock (SsidGate)
        {
            _ssidCache = result;
            _ssidCacheInterface = interfaceName;
            _ssidCacheAt = Environment.TickCount64;
        }

        return result;
    }

    private static bool HasWirelessAdapter()
    {
        try
        {
            foreach (var nic in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (nic.NetworkInterfaceType == NetworkInterfaceType.Wireless80211)
                {
                    return true;
                }
            }
        }
        catch
        {
            // Treat a query failure as "unknown", not as no Wi-Fi.
            return true;
        }

        return false;
    }

    [DllImport("iphlpapi.dll", ExactSpelling = true)]
    private static extern int SendARP(uint destinationIp, uint sourceIp, byte[] macAddress, ref uint physicalAddressLength);
}
