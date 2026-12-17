package de.zonlykroks.p2p.nat;

import de.zonlykroks.p2p.Codec;
import de.zonlykroks.p2p.transport.TunnelEndpoint;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Last-resort public address discovery through public internet services: STUN binding requests sent from the
 * tunnel socket itself (so the answer is the real NAT mapping for that socket), then plain HTTPS "what is my IP"
 * services if UDP to STUN is blocked.
 */
final class PublicServices {

    private static final String[] STUN_SERVERS = {
            "stun.cloudflare.com:3478",
            "stun.l.google.com:19302",
            "stun1.l.google.com:19302",
    };
    private static final String[] HTTP_SERVICES = {
            "https://api.ipify.org",
            "https://checkip.amazonaws.com",
            "https://icanhazip.com",
    };
    private static final int MAGIC_COOKIE = 0x2112A442;
    private static final SecureRandom RANDOM = new SecureRandom();

    private PublicServices() {
    }

    record StunResult(InetSocketAddress mapped, String server, boolean symmetric) {
    }

    // ------------------------------------------------------------------ STUN

    /** Asks up to two STUN servers for our tunnel socket's public mapping. Null if none answered. */
    static StunResult stun(TunnelEndpoint endpoint, Consumer<String> log) {
        List<InetSocketAddress> servers = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (String server : STUN_SERVERS) {
            if (servers.size() >= 2) break;
            InetSocketAddress resolved = resolveIpv4(server);
            if (resolved != null) {
                servers.add(resolved);
                names.add(server);
            }
        }
        if (servers.isEmpty()) {
            log.accept("[P2P] STUN: could not resolve any STUN server");
            return null;
        }

        int n = servers.size();
        byte[][] txIds = new byte[n][12];
        Map<String, Integer> byTx = new ConcurrentHashMap<>();
        for (int i = 0; i < n; i++) {
            RANDOM.nextBytes(txIds[i]);
            byTx.put(HexFormat.of().formatHex(txIds[i]), i);
        }
        InetSocketAddress[] answers = new InetSocketAddress[n];
        Object signal = new Object();

        endpoint.setForeignDatagramListener((data, src) -> {
            if (data.length < 20 || NetUtil.readShort(data, 0) != 0x0101) return;
            if ((int) NetUtil.readUInt(data, 4) != MAGIC_COOKIE) return;
            Integer index = byTx.get(HexFormat.of().formatHex(data, 8, 20));
            if (index == null) return;
            InetSocketAddress mapped = parseMappedAddress(data);
            if (mapped == null) return;
            synchronized (signal) {
                if (answers[index] == null) answers[index] = mapped;
                signal.notifyAll();
            }
        });
        try {
            for (int round = 0; round < 5; round++) {
                for (int i = 0; i < n; i++) {
                    synchronized (signal) {
                        if (answers[i] != null) continue;
                    }
                    endpoint.sendRaw(bindingRequest(txIds[i]), servers.get(i));
                }
                long deadline = System.currentTimeMillis() + 250L + round * 150L;
                synchronized (signal) {
                    while (true) {
                        int got = count(answers);
                        if (got == n || (got > 0 && round >= 2)) break;
                        long left = deadline - System.currentTimeMillis();
                        if (left <= 0) break;
                        signal.wait(left);
                    }
                    int got = count(answers);
                    if (got == n || (got > 0 && round >= 2)) break;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            endpoint.setForeignDatagramListener(null);
        }

        InetSocketAddress first = null;
        String firstName = null;
        boolean symmetric = false;
        synchronized (signal) {
            for (int i = 0; i < n; i++) {
                if (answers[i] == null) continue;
                if (first == null) {
                    first = answers[i];
                    firstName = names.get(i);
                } else if (!Codec.sameAddress(first, answers[i])) {
                    symmetric = true;
                }
            }
        }
        if (first == null) {
            log.accept("[P2P] STUN: no answer (UDP to the internet may be blocked)");
            return null;
        }
        log.accept("[P2P] STUN (" + firstName + ") sees us as " + Codec.formatAddress(first)
                + (symmetric ? " - mapping differs per destination (symmetric NAT), hole punching may fail" : ""));
        return new StunResult(first, firstName, symmetric);
    }

    private static int count(Object[] values) {
        int c = 0;
        for (Object v : values) if (v != null) c++;
        return c;
    }

    private static byte[] bindingRequest(byte[] txId) {
        ByteBuffer b = ByteBuffer.allocate(20);
        b.putShort((short) 0x0001).putShort((short) 0).putInt(MAGIC_COOKIE).put(txId);
        return b.array();
    }

    /** XOR-MAPPED-ADDRESS (preferred) or MAPPED-ADDRESS, IPv4 only. */
    static InetSocketAddress parseMappedAddress(byte[] msg) {
        int length = NetUtil.readShort(msg, 2);
        int end = Math.min(msg.length, 20 + length);
        InetSocketAddress plain = null;
        int off = 20;
        while (off + 4 <= end) {
            int type = NetUtil.readShort(msg, off);
            int len = NetUtil.readShort(msg, off + 2);
            int value = off + 4;
            if (value + len > end) break;
            if ((type == 0x0020 || type == 0x0001) && len >= 8 && msg[value + 1] == 0x01) {
                int port = NetUtil.readShort(msg, value + 2);
                byte[] ip = Arrays.copyOfRange(msg, value + 4, value + 8);
                if (type == 0x0020) {
                    port ^= MAGIC_COOKIE >>> 16;
                    for (int i = 0; i < 4; i++) ip[i] ^= (byte) (MAGIC_COOKIE >>> (24 - 8 * i));
                }
                try {
                    InetSocketAddress addr = new InetSocketAddress(InetAddress.getByAddress(ip), port);
                    if (type == 0x0020) return addr;
                    plain = addr;
                } catch (IOException ignored) {
                }
            }
            off = value + ((len + 3) & ~3);
        }
        return plain;
    }

    private static InetSocketAddress resolveIpv4(String hostPort) {
        int colon = hostPort.lastIndexOf(':');
        String host = hostPort.substring(0, colon);
        int port = Integer.parseInt(hostPort.substring(colon + 1));
        try {
            for (InetAddress a : InetAddress.getAllByName(host)) {
                if (a instanceof Inet4Address) return new InetSocketAddress(a, port);
            }
        } catch (IOException ignored) {
        }
        return null;
    }

    // ------------------------------------------------------------------ HTTPS

    /** Public IPv4 from a "what is my IP" web service, or null. Says nothing about the UDP port mapping. */
    static InetAddress httpPublicIp(Consumer<String> log) {
        for (String service : HTTP_SERVICES) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) URI.create(service).toURL().openConnection();
                conn.setConnectTimeout(2500);
                conn.setReadTimeout(2500);
                conn.setInstanceFollowRedirects(false);
                conn.setRequestProperty("User-Agent", "p2p-mod");
                if (conn.getResponseCode() != 200) continue;
                String text;
                try (InputStream in = conn.getInputStream()) {
                    text = new String(in.readNBytes(64), StandardCharsets.US_ASCII).trim();
                }
                InetAddress ip = Codec.parseIp(text);
                if (NetUtil.isPublicIpv4(ip)) {
                    log.accept("[P2P] " + URI.create(service).getHost() + " reports public IP " + ip.getHostAddress());
                    return ip;
                }
            } catch (IOException | RuntimeException e) {
                log.accept("[P2P] " + service + " failed: " + e.getMessage());
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        return null;
    }
}
