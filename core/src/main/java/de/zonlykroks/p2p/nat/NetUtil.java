package de.zonlykroks.p2p.nat;

import de.zonlykroks.p2p.Codec;

import java.io.IOException;
import java.io.InputStream;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Small IPv4 / routing helpers used by the NAT discovery clients. Pure JDK. */
final class NetUtil {

    private static final Pattern WINDOWS_DEFAULT_ROUTE =
            Pattern.compile("^\\s*0\\.0\\.0\\.0\\s+0\\.0\\.0\\.0\\s+(\\d{1,3}(?:\\.\\d{1,3}){3})\\s", Pattern.MULTILINE);
    private static final Pattern BSD_DEFAULT_ROUTE =
            Pattern.compile("gateway:\\s*(\\d{1,3}(?:\\.\\d{1,3}){3})");

    private NetUtil() {
    }

    /** True for a globally routable IPv4 address (not private, CGNAT, loopback, link-local, multicast, ...). */
    static boolean isPublicIpv4(InetAddress address) {
        if (address == null) return false;
        InetAddress a = Codec.normalizeAddress(address);
        if (!(a instanceof Inet4Address)) return false;
        byte[] b = a.getAddress();
        int b0 = b[0] & 0xFF;
        int b1 = b[1] & 0xFF;
        int b2 = b[2] & 0xFF;
        int b3 = b[3] & 0xFF;

        if (b0 == 0 || b0 == 10 || b0 == 127 || b0 >= 224) return false;
        if (b0 == 100 && (b1 & 0xC0) == 64) return false;   // 100.64.0.0/10 carrier-grade NAT
        if (b0 == 169 && b1 == 254) return false;           // 169.254.0.0/16 link-local
        if (b0 == 172 && (b1 & 0xF0) == 16) return false;   // 172.16.0.0/12 private
        if (b0 == 192 && b1 == 168) return false;           // 192.168.0.0/16 private
        if (b0 == 192 && b1 == 0 && b2 == 0 && b3 != 9 && b3 != 10) return false; // 192.0.0.0/24, except globally reachable anycast
        if (b0 == 192 && b1 == 0 && b2 == 2) return false;  // 192.0.2.0/24 TEST-NET-1
        if (b0 == 192 && b1 == 88 && b2 == 99 && b3 == 2) return false; // 192.88.99.2 6a44 relay anycast
        if (b0 == 198 && (b1 & 0xFE) == 18) return false;   // 198.18.0.0/15 benchmarking
        if (b0 == 198 && b1 == 51 && b2 == 100) return false; // 198.51.100.0/24 TEST-NET-2
        return b0 != 203 || b1 != 0 || b2 != 113; // 203.0.113.0/24 TEST-NET-3
    }

    /** The first public IPv4 address bound to a local interface, i.e. this machine is not behind a NAT. */
    static InetAddress publicInterfaceAddress() {
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                NetworkInterface ni = interfaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addresses = ni.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress addr = addresses.nextElement();
                    if (isPublicIpv4(addr)) return addr;
                }
            }
        } catch (IOException | RuntimeException ignored) {
        }
        return null;
    }

    /** The local IPv4 address the OS would use to reach {@code target}, or null. No packet is sent. */
    static InetAddress localAddressToward(InetAddress target) {
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.connect(target, 9);
            InetAddress local = socket.getLocalAddress();
            if (local == null || local.isAnyLocalAddress()) return null;
            return local instanceof Inet4Address ? local : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * IPv4 default gateways, most likely first. Reads the OS routing table (Linux {@code /proc/net/route},
     * Windows {@code route print}, macOS/BSD {@code route get}); falls back to guessing the first host address
     * of each private local subnet.
     */
    static List<InetAddress> defaultGateways() {
        List<InetAddress> out = new ArrayList<>();
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        try {
            if (os.contains("linux")) {
                fromProcNetRoute(out);
            } else if (os.contains("win")) {
                fromCommand(out, List.of("route", "print", "-4", "0.0.0.0"), WINDOWS_DEFAULT_ROUTE);
            } else if (os.contains("mac") || os.contains("bsd") || os.contains("darwin")) {
                fromCommand(out, List.of("route", "-n", "get", "default"), BSD_DEFAULT_ROUTE);
            }
        } catch (RuntimeException ignored) {
        }
        if (out.isEmpty()) guessFromInterfaces(out);
        return out;
    }

    private static void addUnique(List<InetAddress> out, InetAddress address) {
        if (address instanceof Inet4Address && !address.isAnyLocalAddress() && !out.contains(address)) {
            out.add(address);
        }
    }

    private static void fromProcNetRoute(List<InetAddress> out) {
        try {
            List<String> lines = Files.readAllLines(Path.of("/proc/net/route"));
            for (String line : lines.subList(Math.min(1, lines.size()), lines.size())) {
                String[] cols = line.trim().split("\\s+");
                if (cols.length < 3 || !cols[1].equals("00000000")) continue;
                long v = Long.parseLong(cols[2], 16);
                byte[] bytes = {(byte) v, (byte) (v >>> 8), (byte) (v >>> 16), (byte) (v >>> 24)};
                addUnique(out, InetAddress.getByAddress(bytes));
            }
        } catch (IOException | RuntimeException ignored) {
        }
    }

    private static void fromCommand(List<InetAddress> out, List<String> command, Pattern pattern) {
        Process process = null;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
            Process p = process;
            byte[][] holder = new byte[1][];
            Thread reader = Thread.startVirtualThread(() -> {
                try (InputStream in = p.getInputStream()) {
                    holder[0] = in.readNBytes(256 * 1024);
                } catch (IOException ignored) {
                }
            });
            if (!process.waitFor(3, TimeUnit.SECONDS)) return;
            reader.join(1000);
            if (holder[0] == null) return;
            Matcher m = pattern.matcher(new String(holder[0], StandardCharsets.UTF_8));
            while (m.find()) {
                InetAddress gw = Codec.parseIp(m.group(1));
                addUnique(out, gw);
            }
        } catch (IOException e) {
            // command not available
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
        }
    }

    private static void guessFromInterfaces(List<InetAddress> out) {
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                NetworkInterface ni = interfaces.nextElement();
                if (!ni.isUp() || ni.isLoopback() || ni.isVirtual() || ni.isPointToPoint()) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    if (!(ia.getAddress() instanceof Inet4Address addr) || !addr.isSiteLocalAddress()) continue;
                    int prefix = ia.getNetworkPrefixLength();
                    if (prefix < 8 || prefix > 30) continue;
                    byte[] b = addr.getAddress();
                    int ip = ((b[0] & 0xFF) << 24) | ((b[1] & 0xFF) << 16) | ((b[2] & 0xFF) << 8) | (b[3] & 0xFF);
                    int mask = -1 << 32 - prefix;
                    int first = (ip & mask) + 1;
                    addUnique(out, InetAddress.getByAddress(new byte[]{
                            (byte) (first >>> 24), (byte) (first >>> 16), (byte) (first >>> 8), (byte) first}));
                }
            }
        } catch (IOException | RuntimeException ignored) {
        }
    }

    static int readShort(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    static long readUInt(byte[] b, int off) {
        return ((long) (b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16) | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }
}
