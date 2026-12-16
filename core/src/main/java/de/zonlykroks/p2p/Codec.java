package de.zonlykroks.p2p;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;

/**
 * Small dependency-free helpers shared by the P2P core: room codes, tokens, hex, candidate lists.
 */
public final class Codec {

    public static final int TOKEN_BYTES = 16;
    public static final int ROOM_CODE_LENGTH = 6;
    public static final int ROOM_TAG_BYTES = 8;
    public static final int DEFAULT_RENDEZVOUS_PORT = 47811;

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
        String s = input.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "");
        return s;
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

    /** The room token is also the invite secret. It is encoded as hex so it can be put in a single invite code. */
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

    /** Invite code handed from the host to friends: P2P1-<room>-<token>@<rendezvousHost:port>. */
    public static String inviteCode(String room, byte[] token, InetSocketAddress rendezvous) {
        String base = "P2P1-" + room + "-" + hex(token);
        return rendezvous == null ? base : base + "@" + formatAddress(rendezvous);
    }

    /** Parses an invite code. Returns null if malformed. */
    public static Invite parseInvite(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        InetSocketAddress rendezvous = null;
        int at = s.lastIndexOf('@');
        if (at >= 0) {
            rendezvous = parseAddress(s.substring(at + 1));
            if (rendezvous == null) return null;
            s = s.substring(0, at).trim();
        }
        if (s.regionMatches(true, 0, "P2P1-", 0, 5)) {
            s = s.substring(5);
        }
        String[] parts = s.split("-");
        if (parts.length == 2) {
            String room = normalizeRoomCode(parts[0]);
            if (!isValidRoomCode(room)) return null;
            try {
                byte[] token = unhex(parts[1].trim());
                if (token.length != TOKEN_BYTES) return null;
                return new Invite(room, token, rendezvous);
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
        // also accept "<room> <tokenhex>" separated by whitespace
        String[] ws = s.split("[\\s]+");
        if (ws.length == 2) {
            String room = normalizeRoomCode(ws[0]);
            if (!isValidRoomCode(room)) return null;
            try {
                byte[] token = unhex(ws[1].trim());
                if (token.length != TOKEN_BYTES) return null;
                return new Invite(room, token, rendezvous);
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
        return null;
    }

    public record Invite(String room, byte[] token, InetSocketAddress rendezvous) {
    }

    /** Collects local candidate addresses for the given local port. Loopback is included for same-machine tests. */
    public static List<InetSocketAddress> localCandidates(int localPort) {
        List<InetSocketAddress> result = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface ni = interfaces.nextElement();
                try {
                    if (!ni.isUp()) continue;
                } catch (SocketException ignored) {
                    continue;
                }
                Enumeration<InetAddress> addresses = ni.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress addr = addresses.nextElement();
                    // The tunnel socket is an IPv4 DatagramChannel for now, so only advertise IPv4 candidates.
                    if (!(addr instanceof Inet4Address)) continue;
                    if (addr.isMulticastAddress() || addr.isAnyLocalAddress()) continue;
                    result.add(new InetSocketAddress(addr, localPort));
                }
            }
        } catch (SocketException | RuntimeException ignored) {
            // fall through with whatever we have
        }
        if (result.isEmpty()) {
            try {
                result.add(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), localPort));
            } catch (Exception ignored) {
            }
        }
        return result;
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

    public static String formatCandidates(List<InetSocketAddress> candidates) {
        if (candidates == null || candidates.isEmpty()) return "-";
        StringBuilder sb = new StringBuilder();
        for (InetSocketAddress c : candidates) {
            if (sb.length() > 0) sb.append(',');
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
