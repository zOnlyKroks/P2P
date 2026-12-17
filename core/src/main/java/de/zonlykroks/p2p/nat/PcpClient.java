package de.zonlykroks.p2p.nat;

import de.zonlykroks.p2p.Codec;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.PortUnreachableException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Port Control Protocol (RFC 6887) client with NAT-PMP (RFC 6886) fallback. Both talk only to the local router
 * on UDP 5351. A successful MAP request returns the router's public address and a forwarded external port.
 */
final class PcpClient {

    static final int PORT = 5351;
    private static final int REQUESTED_LIFETIME = 7200;
    private static final int[] PCP_TIMEOUTS_MS = {250, 500, 750};
    private static final int[] NATPMP_TIMEOUTS_MS = {250, 500};
    private static final SecureRandom RANDOM = new SecureRandom();

    private PcpClient() {
    }

    private static final class NoServer extends IOException {
        NoServer(String message) {
            super(message);
        }
    }

    /** Tries PCP, then NAT-PMP, on one gateway. Returns null when the gateway speaks neither. */
    static PortMapping map(InetAddress gateway, int internalPort, Consumer<String> log) {
        InetAddress local = NetUtil.localAddressToward(gateway);
        if (local == null) return null;
        boolean tryNatPmp;
        try {
            PortMapping m = mapPcp(gateway, local, internalPort, log);
            if (m != null) return m;
            tryNatPmp = true;
        } catch (NoServer e) {
            log.accept("[P2P] PCP: " + e.getMessage());
            tryNatPmp = !(e.getMessage() != null && e.getMessage().contains("unreachable"));
        } catch (IOException e) {
            log.accept("[P2P] PCP failed on " + gateway.getHostAddress() + ": " + e.getMessage());
            return null;
        }
        if (!tryNatPmp) return null;
        try {
            return mapNatPmp(gateway, internalPort, log);
        } catch (IOException e) {
            log.accept("[P2P] NAT-PMP: " + e.getMessage());
            return null;
        }
    }

    // ------------------------------------------------------------------ PCP

    private static byte[] pcpMapRequest(InetAddress local, byte[] nonce, int internalPort, int suggestedPort,
                                        InetAddress suggestedIp, int lifetime) {
        ByteBuffer b = ByteBuffer.allocate(60);
        b.put((byte) 2).put((byte) 1).putShort((short) 0).putInt(lifetime);
        b.put(toMappedV6(local));
        b.put(nonce);
        b.put((byte) 17).put(new byte[3]);
        b.putShort((short) internalPort).putShort((short) suggestedPort);
        b.put(toMappedV6(suggestedIp));
        return b.array();
    }

    /** Returns a mapping, null if the gateway only speaks NAT-PMP, or throws NoServer / IOException. */
    private static PortMapping mapPcp(InetAddress gateway, InetAddress local, int internalPort, Consumer<String> log) throws IOException {
        byte[] nonce = new byte[12];
        RANDOM.nextBytes(nonce);
        byte[] request = pcpMapRequest(local, nonce, internalPort, internalPort, null, REQUESTED_LIFETIME);
        byte[] resp = exchange(gateway, request, PCP_TIMEOUTS_MS,
                d -> d.length >= 4 && (d[0] == 0 || (d[0] == 2 && (d[1] & 0xFF) == 0x81)));
        if (resp[0] == 0) return null; // NAT-PMP server answering "unsupported version"
        int result = resp[3] & 0xFF;
        if (result == 1) return null;  // UNSUPP_VERSION
        if (result != 0) throw new IOException("router refused MAP (" + pcpResultName(result) + ")");
        PcpMap map = parsePcpMap(resp, nonce);
        if (map == null) throw new IOException("malformed MAP response");
        if (!NetUtil.isPublicIpv4(map.external.getAddress())) {
            // Router is itself behind another NAT: the forward is useless from the internet.
            deletePcp(gateway, local, nonce, internalPort);
            throw new IOException("router's external address " + map.external.getAddress().getHostAddress()
                    + " is not public (double NAT / CGNAT)");
        }
        log.accept("[P2P] PCP mapped UDP " + internalPort + " -> " + Codec.formatAddress(map.external)
                + " for " + map.lifetime + "s via " + gateway.getHostAddress());
        PcpMapping mapping = new PcpMapping(gateway, local, nonce, internalPort, map.external, log);
        mapping.activate(map.lifetime);
        return mapping;
    }

    private record PcpMap(InetSocketAddress external, long lifetime) {
    }

    private static PcpMap parsePcpMap(byte[] resp, byte[] nonce) {
        if (resp.length < 60) return null;
        if (!Arrays.equals(Arrays.copyOfRange(resp, 24, 36), nonce)) return null;
        long lifetime = NetUtil.readUInt(resp, 4);
        int extPort = NetUtil.readShort(resp, 42);
        try {
            InetAddress ip = Codec.normalizeAddress(InetAddress.getByAddress(Arrays.copyOfRange(resp, 44, 60)));
            return new PcpMap(new InetSocketAddress(ip, extPort), lifetime);
        } catch (IOException e) {
            return null;
        }
    }

    private static void deletePcp(InetAddress gateway, InetAddress local, byte[] nonce, int internalPort) throws IOException {
        byte[] request = pcpMapRequest(local, nonce, internalPort, 0, null, 0);
        exchange(gateway, request, PCP_TIMEOUTS_MS, d -> d.length >= 4 && d[0] == 2 && (d[1] & 0xFF) == 0x81);
    }

    private static final class PcpMapping extends PortMapping {
        private final InetAddress gateway;
        private final InetAddress local;
        private final byte[] nonce;

        PcpMapping(InetAddress gateway, InetAddress local, byte[] nonce, int internalPort, InetSocketAddress external, Consumer<String> log) {
            super(NatDiscovery.Method.PCP, internalPort, external, log);
            this.gateway = gateway;
            this.local = local;
            this.nonce = nonce;
        }

        @Override
        protected long renew() throws IOException {
            InetSocketAddress ext = external();
            byte[] request = pcpMapRequest(local, nonce, internalPort, ext.getPort(), ext.getAddress(), REQUESTED_LIFETIME);
            byte[] resp = exchange(gateway, request, PCP_TIMEOUTS_MS, d -> d.length >= 4 && d[0] == 2 && (d[1] & 0xFF) == 0x81);
            int result = resp[3] & 0xFF;
            if (result != 0) throw new IOException(pcpResultName(result));
            PcpMap map = parsePcpMap(resp, nonce);
            if (map == null) throw new IOException("malformed MAP response");
            updateExternal(map.external);
            return map.lifetime;
        }

        @Override
        protected void delete() throws IOException {
            deletePcp(gateway, local, nonce, internalPort);
        }
    }

    private static String pcpResultName(int code) {
        return switch (code) {
            case 2 -> "NOT_AUTHORIZED";
            case 3 -> "MALFORMED_REQUEST";
            case 4 -> "UNSUPP_OPCODE";
            case 5 -> "UNSUPP_OPTION";
            case 6 -> "MALFORMED_OPTION";
            case 7 -> "NETWORK_FAILURE";
            case 8 -> "NO_RESOURCES";
            case 9 -> "UNSUPP_PROTOCOL";
            case 10 -> "USER_EX_QUOTA";
            case 11 -> "CANNOT_PROVIDE_EXTERNAL";
            case 12 -> "ADDRESS_MISMATCH";
            case 13 -> "EXCESSIVE_REMOTE_PEERS";
            default -> "result " + code;
        };
    }

    // ------------------------------------------------------------------ NAT-PMP

    private static PortMapping mapNatPmp(InetAddress gateway, int internalPort, Consumer<String> log) throws IOException {
        byte[] addrResp = exchange(gateway, new byte[]{0, 0}, NATPMP_TIMEOUTS_MS,
                d -> d.length >= 12 && d[0] == 0 && (d[1] & 0xFF) == 128);
        int addrResult = NetUtil.readShort(addrResp, 2);
        if (addrResult != 0) throw new IOException("router refused external address request (result " + addrResult + ")");
        InetAddress externalIp = InetAddress.getByAddress(Arrays.copyOfRange(addrResp, 8, 12));
        if (!NetUtil.isPublicIpv4(externalIp)) {
            throw new IOException("router's external address " + externalIp.getHostAddress() + " is not public (double NAT / CGNAT)");
        }
        NatPmpMap map = natPmpMap(gateway, internalPort, internalPort, REQUESTED_LIFETIME);
        InetSocketAddress external = new InetSocketAddress(externalIp, map.externalPort);
        log.accept("[P2P] NAT-PMP mapped UDP " + internalPort + " -> " + Codec.formatAddress(external)
                + " for " + map.lifetime + "s via " + gateway.getHostAddress());
        NatPmpMapping mapping = new NatPmpMapping(gateway, internalPort, external, log);
        mapping.activate(map.lifetime);
        return mapping;
    }

    private record NatPmpMap(int externalPort, long lifetime) {
    }

    private static NatPmpMap natPmpMap(InetAddress gateway, int internalPort, int suggestedPort, int lifetime) throws IOException {
        ByteBuffer b = ByteBuffer.allocate(12);
        b.put((byte) 0).put((byte) 1).putShort((short) 0)
                .putShort((short) internalPort).putShort((short) suggestedPort).putInt(lifetime);
        byte[] resp = exchange(gateway, b.array(), NATPMP_TIMEOUTS_MS,
                d -> d.length >= 16 && d[0] == 0 && (d[1] & 0xFF) == 129 && NetUtil.readShort(d, 8) == internalPort);
        int result = NetUtil.readShort(resp, 2);
        if (result != 0) throw new IOException("router refused UDP mapping (result " + result + ")");
        return new NatPmpMap(NetUtil.readShort(resp, 10), NetUtil.readUInt(resp, 12));
    }

    private static final class NatPmpMapping extends PortMapping {
        private final InetAddress gateway;

        NatPmpMapping(InetAddress gateway, int internalPort, InetSocketAddress external, Consumer<String> log) {
            super(NatDiscovery.Method.NAT_PMP, internalPort, external, log);
            this.gateway = gateway;
        }

        @Override
        protected long renew() throws IOException {
            InetSocketAddress ext = external();
            NatPmpMap map = natPmpMap(gateway, internalPort, ext.getPort(), REQUESTED_LIFETIME);
            updateExternal(new InetSocketAddress(ext.getAddress(), map.externalPort));
            return map.lifetime;
        }

        @Override
        protected void delete() throws IOException {
            natPmpMap(gateway, internalPort, 0, 0);
        }
    }

    // ------------------------------------------------------------------ transport

    /** Sends {@code request} to gateway:5351 with retransmits until a datagram accepted by {@code accept} arrives. */
    private static byte[] exchange(InetAddress gateway, byte[] request, int[] timeouts, Predicate<byte[]> accept) throws IOException {
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.connect(gateway, PORT);
            byte[] buf = new byte[1100];
            for (int timeout : timeouts) {
                socket.send(new DatagramPacket(request, request.length));
                long deadline = System.currentTimeMillis() + timeout;
                while (true) {
                    long left = deadline - System.currentTimeMillis();
                    if (left <= 0) break;
                    socket.setSoTimeout((int) left);
                    DatagramPacket packet = new DatagramPacket(buf, buf.length);
                    try {
                        socket.receive(packet);
                    } catch (SocketTimeoutException e) {
                        break;
                    } catch (PortUnreachableException e) {
                        throw new NoServer(gateway.getHostAddress() + " port 5351 unreachable");
                    }
                    byte[] data = Arrays.copyOf(packet.getData(), packet.getLength());
                    if (accept.test(data)) return data;
                }
            }
        }
        throw new NoServer("no answer from " + gateway.getHostAddress() + ":5351");
    }

    /** IPv4 as IPv4-mapped IPv6 (::ffff:a.b.c.d); null means ::ffff:0.0.0.0 ("any IPv4"). */
    private static byte[] toMappedV6(InetAddress address) {
        byte[] out = new byte[16];
        out[10] = (byte) 0xFF;
        out[11] = (byte) 0xFF;
        if (address != null) {
            byte[] raw = Codec.normalizeAddress(address).getAddress();
            if (raw.length == 4) {
                System.arraycopy(raw, 0, out, 12, 4);
            } else if (raw.length == 16) {
                return raw.clone();
            }
        }
        return out;
    }
}
