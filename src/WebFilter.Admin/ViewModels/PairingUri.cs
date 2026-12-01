using System.Globalization;
using System.Net;
using System.Net.Sockets;

namespace WebFilter.Admin.ViewModels;

/// <summary>
/// The text of the pairing QR code (ANDROID-PLAN §5.4): <c>webfilter://pair?h=&lt;ip1&gt;,&lt;ip2&gt;,&lt;name&gt;&amp;p=47800&amp;c=&lt;code&gt;</c>.
/// The Android agent (<c>PairingUri.parse</c> in the hub client) tries the addresses in order and shows the name; the
/// code is the one-time pairing code, so the QR is as secret as the code on the screen and expires with it.
/// </summary>
public static class PairingUri
{
    public const string Prefix = "webfilter://pair?";

    /// <summary>
    /// <paramref name="preferred"/> (the address the parent picked) first, then the other usable addresses in their order.
    /// Link-local (169.254.x.x) and unspecified addresses are left out: no other device on the network can reach them.
    /// Null when none is usable. The name is last, percent-encoded, with commas turned into spaces (a comma separates the entries); it is left out
    /// when blank or when it would read as an address.
    /// </summary>
    public static string? Build(IEnumerable<string> addresses, string? preferred, string? hubName, int port, string code)
    {
        ArgumentNullException.ThrowIfNull(addresses);
        var usable = addresses.Where(IsUsable).Distinct(StringComparer.Ordinal).ToList();
        if (preferred is not null && usable.Remove(preferred)) usable.Insert(0, preferred);
        if (usable.Count == 0) return null;
        var entries = usable.ToList();
        var name = (hubName ?? "").Replace(',', ' ').Trim();
        if (name.Length > 0 && !IPAddress.TryParse(name, out _)) entries.Add(Uri.EscapeDataString(name));
        return string.Create(CultureInfo.InvariantCulture, $"{Prefix}h={string.Join(',', entries)}&p={port}&c={Uri.EscapeDataString(code)}");
    }

    private static bool IsUsable(string? address)
    {
        if (!IPAddress.TryParse(address, out var ip) || IPAddress.Any.Equals(ip) || IPAddress.IPv6Any.Equals(ip)) return false;
        if (ip.AddressFamily == AddressFamily.InterNetwork) return !(ip.GetAddressBytes() is [169, 254, ..]);
        return ip.AddressFamily == AddressFamily.InterNetworkV6 && !ip.IsIPv6LinkLocal;
    }
}
