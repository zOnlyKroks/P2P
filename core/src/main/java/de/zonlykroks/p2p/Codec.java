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

/**
 * Small dependency-free helpers shared by the P2P core: room codes, tokens, hex, candidate lists and
 * the manual out-of-band offer/reply codes used to exchange hole-punching endpoints without any server.
 */
public final class Codec {

    public static final int TOKEN_BYTES = 16;
    public static final int ROOM_CODE_LENGTH = 6;

    private static final String ROOM_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private Codec() {
    }

    /** Creates a 6 character room code without ambiguous characters (no 0/O/1/I). */
    public static String newRoomCode() {
        StringBuilder sb = new StringBuilder(ROOM_CODE_LENGTH);
        for (int i = 0; i < ROOM_CODE_LENGTH; i++) {
            sb.append(ROOM_ALPHABET.charAt(RANDOM.nextInt(ROOM_ALPHABET.length())));
        }
        return sb.toString();
    }

    /** Normalizes user input like "abc-def" or " abc def " to the canonical 6 character form. */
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

    /** Formats a room code for display, e.g. ABC-DEF. */
    public static String formatRoomCode(String code) {
        if (code == null || code.length() != ROOM_CODE_LENGTH) return String.valueOf(code);
        return code.substring(0, 3) + "-" + code.substring(3);
    }

    public static byte[] newToken() {
        byte[] token = new byte[TOKEN_BYTES];
        RANDOM.nextBytes(token);
        return token;
    }

    /** Tokens are encoded as hex so they can be embedded into copy-pasteable invite codes. */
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

    // ------------------------------------------------------------------ manual offer/reply codes

    /**
     * Builds a copy-paste code carrying our candidate endpoints and room token.
     * Role 'A' is the host's offer, role 'B' is a guest's reply. Format:
     * {@code P2P<A|B>-<room>-<tokenHex>-<base64url(candidates)>}.
     */
    public static String buildCode(char role, String room, byte[] token, List<InetSocketAddress> candidates) {
        return buildCode(role, room, token, candidates, 0L);
    }

    public static String buildCode(char role, String room, byte[] token, List<InetSocketAddress> candidates, long peerId) {
        char r = Character.toUpperCase(role);
        if (r != 'A' && r != 'B') throw new IllegalArgumentException("role must be A or B");
        String csv = formatCandidates(candidates);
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
            int bar = decoded.indexOf('|');
            if (bar == 16) {
                try {
                    peerId = Long.parseUnsignedLong(decoded.substring(0, 16), 16);
                    csv = decoded.substring(17);
                } catch (NumberFormatException e) {
                    return null;
                }
            }
            List<InetSocketAddress> candidates = parseCandidates(csv);
            if (candidates.isEmpty()) return null;
            return new PeerCode(role, room, token, candidates, peerId);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public record PeerCode(char role, String room, byte[] token, List<InetSocketAddress> candidates, long peerId) {
    }

    // ------------------------------------------------------------------ addresses / candidates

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

    /** Socket address equality that tolerates IPv4 vs IPv4-mapped IPv6 representations. */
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

    /** Adds a candidate at the front if no equivalent address is already present. */
    public static void addCandidate(List<InetSocketAddress> candidates, InetSocketAddress address) {
        if (address == null) return;
        for (InetSocketAddress existing : candidates) {
            if (sameAddress(existing, address)) return;
        }
        candidates.addFirst(address);
    }

    /** Formats "ip:port" or "[ipv6]:port". */
    public static String formatAddress(InetSocketAddress address) {
        InetAddress a = address.getAddress();
        String host = a != null ? a.getHostAddress() : address.getHostString();
        if (host.indexOf(':') >= 0) {
            return "[" + host + "]:" + address.getPort();
        }
        return host + ":" + address.getPort();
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

    /** Parses a bare IP address (v4 or v6, no port). Returns null if invalid. */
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
