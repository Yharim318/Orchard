package orchard;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/** Network helpers for the phone (same answers as the desktop Net): its addresses, and interfaces for multicast. */
final class Net {

    enum Kind { LAN, TAILSCALE, PUBLIC }

    record Address(String ip, Kind kind, String adapter) {}

    /** Mobile data, USB tethering and the like: never where an Orchard computer is. */
    private static final String[] SKIP = {"rmnet", "ccmni", "pdp", "dummy", "ip6tnl", "sit", "p2p", "rndis", "usb"};

    private Net() {}

    private static boolean skipped(NetworkInterface ni) {
        String name = ni.getName().toLowerCase(Locale.ROOT);
        for (String s : SKIP) if (name.startsWith(s)) return true;
        return false;
    }

    private static List<NetworkInterface> upInterfaces() {
        List<NetworkInterface> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (ni.isUp() && !ni.isLoopback() && !skipped(ni)) out.add(ni);
            }
        } catch (SocketException | RuntimeException e) {
            Log.debug("Cannot list network interfaces: " + e.getMessage());
        }
        return out;
    }

    private static boolean tailscale(InetAddress a, NetworkInterface ni) {
        byte[] b = a.getAddress();
        return (b.length == 4 && (b[0] & 0xff) == 100 && (b[1] & 0xc0) == 64) || ni.getName().startsWith("tun");
    }

    /** Wi-Fi-like interfaces with an IPv4 address that can do multicast (to find Orchard computers). */
    static List<NetworkInterface> lanInterfaces() {
        List<NetworkInterface> out = new ArrayList<>();
        for (NetworkInterface ni : upInterfaces()) {
            try {
                if (ni.isPointToPoint() || !ni.supportsMulticast()) continue;
            } catch (SocketException e) {
                continue;
            }
            for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                if (a instanceof Inet4Address && !tailscale(a, ni) && !a.isLinkLocalAddress()) {
                    out.add(ni);
                    break;
                }
            }
        }
        return out;
    }

    /** IPv4 addresses other devices might reach this phone on: Wi-Fi first, then Tailscale, then others. */
    static List<Address> remoteAddresses() {
        List<Address> out = new ArrayList<>();
        for (NetworkInterface ni : upInterfaces()) {
            for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                if (!(a instanceof Inet4Address) || a.isLoopbackAddress() || a.isLinkLocalAddress()) continue;
                Kind kind = tailscale(a, ni) ? Kind.TAILSCALE : a.isSiteLocalAddress() ? Kind.LAN : Kind.PUBLIC;
                out.add(new Address(a.getHostAddress(), kind, ni.getName()));
            }
        }
        out.sort(Comparator.comparing(Address::kind));
        return out;
    }

    static boolean isIpLiteral(String host) {
        return host.matches("\\d{1,3}(\\.\\d{1,3}){3}") || host.startsWith("[") || host.contains(":");
    }

    /**
     * An address on a private network: loopback, home/office ranges (10/8, 172.16/12, 192.168/16, link-local), the
     * 100.64/10 range Tailscale and carrier NAT use, or an IPv6 unique-local / link-local address. Not a public one.
     */
    static boolean isPrivate(java.net.InetAddress a) {
        if (a == null) return false;
        if (a.isLoopbackAddress() || a.isSiteLocalAddress() || a.isLinkLocalAddress()) return true;
        byte[] b = a.getAddress();
        if (b.length == 4) return (b[0] & 0xff) == 100 && (b[1] & 0xc0) == 64;
        return (b[0] & 0xfe) == 0xfc; // fc00::/7 (Tailscale's IPv6 addresses are in fd7a:115c:a1e0::/48)
    }

    /** Who a request comes from, for rate limits: an IPv4 address, or an IPv6 /64 (one device can use any of those). */
    static String throttleKey(java.net.InetAddress a) {
        if (a == null) return "?";
        byte[] b = a.getAddress();
        if (b.length != 16) return a.getHostAddress();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 8; i += 2) sb.append(Integer.toHexString(((b[i] & 0xff) << 8) | (b[i + 1] & 0xff))).append(':');
        return sb.append(":/64").toString();
    }
}
