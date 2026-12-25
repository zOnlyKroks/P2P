package de.zonlykroks.p2p;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketAddress;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

public final class Codec {

    public static final int TOKEN_BYTES = 16;
    public static final int ROOM_CODE_LENGTH = 6;
    public static final int MAX_NAME_LENGTH = 16;

    private static final String ROOM_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private Codec() {
    }

    public static String newRoomCode() {
        StringBuilder sb = new StringBuilder(ROOM_CODE_LENGTH);
        for (int i = 0; i < ROOM_CODE_LENGTH; i++) {
            sb.append(ROOM_ALPHABET.charAt(RANDOM.nextInt(ROOM_ALPHABET.length())));
        }
        return sb.toString();
    }

    public static String normalizeRoomCode(String input) {
        if (input == null) return "";
        return input.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "");
    }

    public static boolean isValidRoomCode(String code) {
        if (code == null || code.length() != ROOM_CODE_LENGTH) return false;
        for (int i = 0; i < code.length(); i++) {
            if (ROOM_ALPHABET.indexOf(code.charAt(i)) < 0) return false;
        }
        return true;
    }

    public static String formatRoomCode(String code) {
        if (code == null || code.length() != ROOM_CODE_LENGTH) return String.valueOf(code);
        return code.substring(0, 3) + "-" + code.substring(3);
    }

    public static byte[] newToken() {
        byte[] token = new byte[TOKEN_BYTES];
        RANDOM.nextBytes(token);
        return token;
    }

    public static String hex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = HEX[v >>> 4];
            out[i * 2 + 1] = HEX[v & 0x0F];
        }
        return new String(out);
    }

    public static byte[] unhex(String s) {
        if (s == null || (s.length() & 1) != 0) {
            throw new IllegalArgumentException("invalid hex string");
        }
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(s.charAt(i * 2), 16);
            int lo = Character.digit(s.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) throw new IllegalArgumentException("invalid hex string");
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    public static long randomLong() {
        return RANDOM.nextLong();
    }

    public static String buildCode(char role, String room, byte[] token, List<InetSocketAddress> candidates) {
        return buildCode(role, room, token, candidates, 0L, "");
    }

    /**
     * Format: {@code P2P<A|B>-<room>-<tokenHex>-<base64url(peerId|candidates[,|name])>}, A = host offer, B = guest reply.
     * The comma before the name lets versions without names skip it as an unparseable candidate.
     */
    public static String buildCode(char role, String room, byte[] token, List<InetSocketAddress> candidates, long peerId, String name) {
        char r = Character.toUpperCase(role);
        if (r != 'A' && r != 'B') throw new IllegalArgumentException("role must be A or B");
        String csv = formatCandidates(candidates);
        String cleanName = cleanName(name);
        if (!cleanName.isEmpty()) csv += ",|" + cleanName;
        String peerHex = String.format("%016x", peerId);
        String payload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString((peerHex + "|" + csv).getBytes(StandardCharsets.UTF_8));
        return "P2P" + r + "-" + room + "-" + hex(token) + "-" + payload;
    }

    public static PeerCode parseCode(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.length() < 6 || !s.regionMatches(true, 0, "P2P", 0, 3)) return null;
        char role = Character.toUpperCase(s.charAt(3));
        if (role != 'A' && role != 'B') return null;
        if (s.charAt(4) != '-') return null;
        String rest = s.substring(5);
        String[] parts = rest.split("-", 3);
        if (parts.length != 3) return null;
        String room = normalizeRoomCode(parts[0]);
        if (!isValidRoomCode(room)) return null;
        byte[] token;
        try {
            token = unhex(parts[1].trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (token.length != TOKEN_BYTES) return null;
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(parts[2].trim()), StandardCharsets.UTF_8);
            long peerId = 0L;
            String csv = decoded;
            String name = "";
            int bar = decoded.indexOf('|');
            if (bar == 16) {
                try {
                    peerId = Long.parseUnsignedLong(decoded.substring(0, 16), 16);
                    csv = decoded.substring(17);
                } catch (NumberFormatException e) {
                    return null;
                }
            }
            int nameBar = csv.indexOf('|');
            if (nameBar >= 0) {
                name = cleanName(csv.substring(nameBar + 1));
                csv = csv.substring(0, nameBar);
            }
            List<InetSocketAddress> candidates = parseCandidates(csv);
            if (candidates.isEmpty()) return null;
            return new PeerCode(role, room, token, candidates, peerId, name);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public record PeerCode(char role, String room, byte[] token, List<InetSocketAddress> candidates, long peerId, String name) {
    }

    /** Names come from the other player's code, so only keep what a Minecraft username can contain. */
    private static String cleanName(String name) {
        if (name == null) return "";
        String clean = name.replaceAll("[^A-Za-z0-9_]", "");
        return clean.length() > MAX_NAME_LENGTH ? clean.substring(0, MAX_NAME_LENGTH) : clean;
    }

    /** Normalizes IPv4-mapped IPv6 addresses so a dual-stack socket matches plain IPv4 addresses. */
    public static InetAddress normalizeAddress(InetAddress address) {
        if (address instanceof Inet6Address) {
            byte[] bytes = address.getAddress();
            if (bytes.length == 16) {
                boolean mapped = true;
                for (int i = 0; i < 10; i++) {
                    if (bytes[i] != 0) {
                        mapped = false;
                        break;
                    }
                }
                if (mapped && (bytes[10] & 0xFF) == 0xFF && (bytes[11] & 0xFF) == 0xFF) {
                    try {
                        return InetAddress.getByAddress(new byte[]{bytes[12], bytes[13], bytes[14], bytes[15]});
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        return address;
    }

    /** Treats IPv4 and IPv4-mapped IPv6 addresses as equal. */
    public static boolean sameAddress(SocketAddress a, SocketAddress b) {
        if (a == null || b == null) return false;
        if (a.equals(b)) return true;
        if (!(a instanceof InetSocketAddress ia) || !(b instanceof InetSocketAddress ib)) return false;
        if (ia.getPort() != ib.getPort()) return false;
        InetAddress aa = ia.getAddress();
        InetAddress ab = ib.getAddress();
        if (aa == null || ab == null) return false;
        return normalizeAddress(aa).equals(normalizeAddress(ab));
    }

    /**
     * Collects local candidate addresses for the given local port, ordered for compact codes:
     * IPv4 first (LAN + loopback), then up to two global IPv6 addresses and one ULA address.
     */
    public static List<InetSocketAddress> localCandidates(int localPort) {
        List<InetSocketAddress> v4 = new ArrayList<>();
        List<InetSocketAddress> v6Global = new ArrayList<>();
        List<InetSocketAddress> v6Ula = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                NetworkInterface ni = interfaces.nextElement();
                try {
                    if (!ni.isUp()) continue;
                } catch (SocketException ignored) {
                    continue;
                }
                Enumeration<InetAddress> addresses = ni.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress addr = addresses.nextElement();
                    if (addr.isMulticastAddress() || addr.isAnyLocalAddress()) continue;
                    if (addr instanceof Inet4Address) {
                        v4.add(new InetSocketAddress(addr, localPort));
                    } else if (addr instanceof Inet6Address) {
                        // Link-local needs a scope id, loopback ::1 is not useful to advertise.
                        if (addr.isLinkLocalAddress() || addr.isLoopbackAddress()) continue;
                        byte first = addr.getAddress()[0];
                        if ((first & 0xFE) == 0xFC) {
                            v6Ula.add(new InetSocketAddress(addr, localPort));
                        } else {
                            v6Global.add(new InetSocketAddress(addr, localPort));
                        }
                    }
                }
            }
        } catch (SocketException | RuntimeException ignored) {
            // fall through with whatever we have
        }
        List<InetSocketAddress> result = new ArrayList<>(v4);
        if (!v6Global.isEmpty()) addCandidate(result, v6Global.getFirst());
        if (!v6Ula.isEmpty()) addCandidate(result, v6Ula.getFirst());
        if (result.isEmpty()) {
            try {
                result.add(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), localPort));
            } catch (Exception ignored) {
            }
        }
        return result;
    }

    public static void addCandidate(List<InetSocketAddress> candidates, InetSocketAddress address) {
        if (address == null) return;
        for (InetSocketAddress existing : candidates) {
            if (sameAddress(existing, address)) return;
        }
        candidates.addFirst(address);
    }

    public static String formatAddress(InetSocketAddress address) {
        InetAddress a = address.getAddress();
        String host = a != null ? a.getHostAddress() : address.getHostString();
        if (host.indexOf(':') >= 0) {
            return "[" + host + "]:" + address.getPort();
        }
        return host + ":" + address.getPort();
    }

    /** Address for log output: anything that isn't local is hidden, since players post their logs publicly. */
    public static String redact(InetAddress address) {
        InetAddress a = normalizeAddress(address);
        if (a == null) return "?";
        if (a.isLoopbackAddress() || (a instanceof Inet4Address && (a.isSiteLocalAddress() || a.isLinkLocalAddress()))) {
            return a.getHostAddress();
        }
        return a instanceof Inet4Address ? "<IPv4>" : "<IPv6>";
    }

    public static String redact(InetSocketAddress address) {
        return address == null ? "?" : redact(address.getAddress()) + ":" + address.getPort();
    }

    public static String redact(List<InetSocketAddress> addresses) {
        return addresses.stream().map(Codec::redact).collect(Collectors.joining(", "));
    }

    public static InetSocketAddress parseAddress(String s) {
        if (s == null) return null;
        s = s.trim();
        if (s.isEmpty()) return null;
        try {
            if (s.startsWith("[")) {
                int close = s.indexOf(']');
                if (close < 0) return null;
                String host = s.substring(1, close);
                int port = Integer.parseInt(s.substring(close + 2)); // skip ]:
                return new InetSocketAddress(InetAddress.getByName(host), port);
            }
            int idx = s.lastIndexOf(':');
            if (idx <= 0) return null;
            String host = s.substring(0, idx);
            int port = Integer.parseInt(s.substring(idx + 1));
            return new InetSocketAddress(InetAddress.getByName(host), port);
        } catch (Exception e) {
            return null;
        }
    }

    /** Returns null if invalid. */
    public static InetAddress parseIp(String s) {
        if (s == null) return null;
        s = s.trim();
        if (s.isEmpty()) return null;
        if (s.indexOf(':') >= 0 || s.matches("[0-9.]+")) {
            try {
                // literal IP only, never trigger DNS lookups for hostnames
                if (s.indexOf(':') < 0) {
                    String[] parts = s.split("\\.");
                    if (parts.length != 4) return null;
                    for (String p : parts) {
                        int v = Integer.parseInt(p);
                        if (v < 0 || v > 255) return null;
                    }
                }
                return InetAddress.getByName(s);
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    public static String formatCandidates(List<InetSocketAddress> candidates) {
        if (candidates == null || candidates.isEmpty()) return "-";
        StringBuilder sb = new StringBuilder();
        for (InetSocketAddress c : candidates) {
            if (!sb.isEmpty()) sb.append(',');
            sb.append(formatAddress(c));
        }
        return sb.toString();
    }

    public static List<InetSocketAddress> parseCandidates(String csv) {
        List<InetSocketAddress> out = new ArrayList<>();
        if (csv == null) return out;
        csv = csv.trim();
        if (csv.isEmpty() || csv.equals("-")) return out;
        for (String part : csv.split(",")) {
            InetSocketAddress addr = parseAddress(part);
            if (addr != null && !out.contains(addr)) out.add(addr);
        }
        return Collections.unmodifiableList(out);
    }
}
