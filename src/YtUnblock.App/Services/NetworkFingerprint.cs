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
    private static readonly Lazy<NetworkIdentity> Cached = new(Build);

    public static NetworkIdentity Get() => Cached.Value;

    /// <summary>
    /// Reads the network again (monitoring uses this to notice a Wi-Fi change).
    /// The cached value is intentionally not updated: callers own the comparison.
    /// </summary>
    public static NetworkIdentity GetFresh() => Build();

    private static NetworkIdentity Build()
    {
        var (interfaceName, gateway) = FindDefaultGateway();
        var mac = ReadGatewayMac(gateway);
        var ssid = ReadSsid(interfaceName);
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
            var psi = new ProcessStartInfo("netsh", "wlan show interfaces")
            {
                UseShellExecute = false,
                CreateNoWindow = true,
                RedirectStandardOutput = true,
                RedirectStandardError = true
            };

            using var process = Process.Start(psi);
            if (process is null)
            {
                return null;
            }

            var output = process.StandardOutput.ReadToEnd();
            if (!process.WaitForExit(3000))
            {
                try
                {
                    process.Kill(entireProcessTree: true);
                }
                catch
                {
                    // ignored
                }

                return null;
            }

            // "SSID" is not localised; BSSID is deliberately not matched.
            var match = Regex.Match(output, @"(?im)^\s*SSID\s*:\s*(?<ssid>.+?)\s*$");
            return match.Success ? match.Groups["ssid"].Value.Trim() : null;
        }
        catch
        {
            return null;
        }
    }

    [DllImport("iphlpapi.dll", ExactSpelling = true)]
    private static extern int SendARP(uint destinationIp, uint sourceIp, byte[] macAddress, ref uint physicalAddressLength);
}
