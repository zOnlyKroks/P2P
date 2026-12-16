package de.zonlykroks.p2p.server;

import de.zonlykroks.p2p.Codec;
import de.zonlykroks.p2p.transport.TunnelEndpoint;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Dependency-free rendezvous + relay server.
 *
 * <p>TCP ({@code CREATE}/{@code JOIN}/{@code DELETE}) manages rooms and hands out random member IDs.
 * UDP on the same port accepts line based {@code BIND} registrations, tells the peers about each other
 * ({@code PEER <memberId> <reflexiveAddr> <candidates>}) and forwards opaque relay datagrams when direct
 * hole punching is not possible.</p>
 */
public final class RendezvousServer implements AutoCloseable {

    private static final long ROOM_IDLE_EXPIRY_MS = 6L * 60 * 60 * 1000;
    private static final int MAX_GUESTS_PER_ROOM = 16;

    private final int port;
    private final ServerSocket tcp;
    private final DatagramChannel udp;
    private final Map<String, Room> rooms = new ConcurrentHashMap<>();
    private final Thread tcpThread;
    private final Thread udpThread;
    private volatile boolean running = true;

    public RendezvousServer(int port) throws IOException {
        this.port = port;
        this.tcp = new ServerSocket();
        this.tcp.setReuseAddress(true);
        this.tcp.bind(new InetSocketAddress(port));
        this.udp = DatagramChannel.open();
        this.udp.setOption(StandardSocketOptions.SO_REUSEADDR, true);
        this.udp.bind(new InetSocketAddress(port));
        this.tcpThread = new Thread(this::acceptLoop, "p2p-rendezvous-tcp");
        this.tcpThread.setDaemon(true);
        this.udpThread = new Thread(this::udpLoop, "p2p-rendezvous-udp");
        this.udpThread.setDaemon(true);
    }

    public int port() {
        return port;
    }

    public void start() {
        tcpThread.start();
        udpThread.start();
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket socket = tcp.accept();
                Thread.startVirtualThread(() -> handleTcp(socket));
            } catch (IOException e) {
                if (running) System.err.println("[rendezvous] accept failed: " + e.getMessage());
            }
        }
    }

    private void handleTcp(Socket socket) {
        try (socket) {
            socket.setSoTimeout(5000);
            BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
            String line = reader.readLine();
            String response = line == null ? "ERR empty" : handleControl(line);
            writer.write(response);
            writer.write('\n');
            writer.flush();
        } catch (IOException ignored) {
        }
    }

    private String handleControl(String line) {
        String[] parts = line.trim().split("\\s+");
        if (parts.length == 0) return "ERR empty";
        try {
            switch (parts[0].toUpperCase(Locale.ROOT)) {
                case "PING" -> {
                    return "PONG";
                }
                case "CREATE" -> {
                    if (parts.length < 3) return "ERR usage CREATE <room> <token> [candidates]";
                    String roomCode = Codec.normalizeRoomCode(parts[1]);
                    if (!Codec.isValidRoomCode(roomCode)) return "ERR invalid room code";
                    if (!validTokenHex(parts[2])) return "ERR invalid token";
                    String csv = parts.length >= 4 ? parts[3] : "-";
                    Room room = new Room(roomCode, parts[2].toLowerCase(Locale.ROOT), decodeCsv(csv));
                    if (rooms.putIfAbsent(roomCode, room) != null) return "ERR room already exists";
                    Member host = new Member(nextMemberId(), room.hostCandidates);
                    room.host = host;
                    return "OK " + host.id;
                }
                case "JOIN" -> {
                    if (parts.length < 3) return "ERR usage JOIN <room> <token> [candidates]";
                    String roomCode = Codec.normalizeRoomCode(parts[1]);
                    Room room = rooms.get(roomCode);
                    if (room == null) return "ERR no such room";
                    if (!room.tokenHex.equalsIgnoreCase(parts[2])) return "ERR no such room";
                    if (room.guests.size() >= MAX_GUESTS_PER_ROOM) return "ERR room full";
                    String csv = parts.length >= 4 ? parts[3] : "-";
                    Member guest = new Member(nextMemberId(), decodeCsv(csv));
                    room.guests.put(guest.id, guest);
                    room.touch();
                    return "OK " + guest.id;
                }
                case "DELETE" -> {
                    if (parts.length < 3) return "ERR usage DELETE <room> <token>";
                    String roomCode = Codec.normalizeRoomCode(parts[1]);
                    Room room = rooms.get(roomCode);
                    if (room == null) return "ERR no such room";
                    if (!room.tokenHex.equalsIgnoreCase(parts[2])) return "ERR no such room";
                    rooms.remove(roomCode);
                    return "OK";
                }
                default -> {
                    return "ERR unknown command";
                }
            }
        } catch (RuntimeException e) {
            return "ERR " + e.getMessage();
        }
    }

    private static boolean validTokenHex(String token) {
        return token != null && token.length() == 32 && token.matches("[0-9a-fA-F]{32}");
    }

    private static List<InetSocketAddress> decodeCsv(String encoded) {
        if (encoded == null || encoded.isBlank() || encoded.equals("-")) return List.of();
        // '_' was used on the wire to avoid whitespace issues
        return new ArrayList<>(Codec.parseCandidates(encoded.replace('_', ',')));
    }

    private long nextMemberId() {
        long id;
        do {
            id = ThreadLocalRandom.current().nextLong() & Long.MAX_VALUE;
        } while (id == 0);
        return id;
    }

    // ------------------------------------------------------------------ UDP

    private void udpLoop() {
        ByteBuffer buf = ByteBuffer.allocate(4096);
        long lastCleanup = System.currentTimeMillis();
        while (running) {
            try {
                buf.clear();
                SocketAddress src = udp.receive(buf);
                if (src == null) continue;
                buf.flip();
                int len = buf.remaining();
                if (len <= 0) continue;
                byte[] data = new byte[len];
                buf.get(data);
                try {
                    handleUdp(data, src);
                } catch (RuntimeException e) {
                    System.err.println("[rendezvous] dropped malformed datagram: " + e);
                }
                long now = System.currentTimeMillis();
                if (now - lastCleanup > 60_000) {
                    lastCleanup = now;
                    cleanup(now);
                }
            } catch (IOException e) {
                if (running) System.err.println("[rendezvous] udp error: " + e.getMessage());
            }
        }
    }

    private void handleUdp(byte[] data, SocketAddress src) throws IOException {
        if (data.length >= 4) {
            int magic = readInt(data, 0);
            if (magic == TunnelEndpoint.MAGIC_RELAY_REQ) {
                handleRelayRequest(data, src);
                return;
            }
        }
        String line = new String(data, StandardCharsets.US_ASCII).trim();
        if (!line.startsWith("BIND ")) return;
        // BIND H|G <room> <tokenHex> <memberId>
        String[] p = line.split("\\s+");
        if (p.length < 5) return;
        String role = p[1].toUpperCase(Locale.ROOT);
        String roomCode = Codec.normalizeRoomCode(p[2]);
        Room room = rooms.get(roomCode);
        if (room == null || !room.tokenHex.equalsIgnoreCase(p[3])) return;
        long memberId;
        long now = System.currentTimeMillis();
        try {
            memberId = Long.parseLong(p[4]);
        } catch (NumberFormatException e) {
            return;
        }
        if (!(src instanceof InetSocketAddress srcAddr)) return;

        if (role.equals("H")) {
            Member host = room.host;
            if (host == null || host.id != memberId) return;
            host.udpAddr = srcAddr;
            host.lastSeen = now;
            room.touch();
            sendText(src, "WAIT");
            for (Member guest : room.guests.values()) {
                if (guest.udpAddr != null) {
                    sendPeer(src, guest);
                    sendPeer(guest.udpAddr, host);
                }
            }
        } else if (role.equals("G")) {
            Member guest = room.guests.get(memberId);
            if (guest == null) return;
            guest.udpAddr = srcAddr;
            guest.lastSeen = now;
            room.touch();
            Member host = room.host;
            if (host != null && host.udpAddr != null) {
                sendPeer(src, host);
                sendPeer(host.udpAddr, guest);
            } else {
                sendText(src, "WAIT");
            }
        }
    }

    private void sendPeer(SocketAddress target, Member member) {
        if (member.udpAddr == null) return;
        String reflexive;
        if (member.udpAddr instanceof InetSocketAddress isa) {
            reflexive = Codec.formatAddress(isa);
        } else {
            reflexive = member.udpAddr.toString();
        }
        String csv = Codec.formatCandidates(member.candidates);
        // '_' is not used in candidate encoding here (commas are fine: line is split with limit 4)
        String line = "PEER " + member.id + " " + reflexive + " " + csv;
        try {
            sendText(target, line);
        } catch (IOException ignored) {
        }
    }

    private void sendText(SocketAddress target, String line) throws IOException {
        udp.send(ByteBuffer.wrap(line.getBytes(StandardCharsets.US_ASCII)), target);
    }

    private void handleRelayRequest(byte[] data, SocketAddress src) throws IOException {
        // magic(4) | roomTag(8) | token(16) | targetMember(8) | payload
        if (data.length < 4 + 8 + 16 + 8 + 13) return;
        String roomCode = new String(data, 4, 8, StandardCharsets.US_ASCII).trim().toUpperCase(Locale.ROOT);
        Room room = rooms.get(roomCode);
        if (room == null) return;
        byte[] token = Arrays.copyOfRange(data, 12, 28);
        if (!MessageDigest.isEqual(token, Codec.unhex(room.tokenHex))) return;

        if (!isRoomMemberAtSource(room, (InetSocketAddress) src)) return;

        long targetId = readLong(data, 28);
        Member target;
        if (room.host != null && room.host.id == targetId) {
            target = room.host;
        } else {
            target = room.guests.get(targetId);
        }
        if (target == null || target.udpAddr == null) return;

        Member sender = findMemberAtSource(room, (InetSocketAddress) src);
        if (sender == null) return;

        int payloadLen = data.length - 36;
        ByteBuffer out = ByteBuffer.allocate(12 + payloadLen);
        out.putInt(TunnelEndpoint.MAGIC_RELAY_FWD);
        out.putLong(sender.id);
        out.put(data, 36, payloadLen);
        out.flip();
        udp.send(out, target.udpAddr);
        room.touch();
    }

    private static boolean isRoomMemberAtSource(Room room, InetSocketAddress src) {
        return findMemberAtSource(room, src) != null;
    }

    private static Member findMemberAtSource(Room room, InetSocketAddress src) {
        if (room.host != null && src.equals(room.host.udpAddr)) return room.host;
        for (Member guest : room.guests.values()) {
            if (src.equals(guest.udpAddr)) return guest;
        }
        return null;
    }

    private void cleanup(long now) {
        rooms.entrySet().removeIf(entry -> now - entry.getValue().lastActive > ROOM_IDLE_EXPIRY_MS);
    }

    @Override
    public void close() {
        running = false;
        try {
            tcp.close();
        } catch (IOException ignored) {
        }
        try {
            udp.close();
        } catch (IOException ignored) {
        }
    }

    public static void main(String[] args) throws Exception {
        int port = Codec.DEFAULT_RENDEZVOUS_PORT;
        for (int i = 0; i < args.length - 1; i++) {
            if (args[i].equals("--port") || args[i].equals("-p")) {
                port = Integer.parseInt(args[i + 1]);
            }
        }
        RendezvousServer server = new RendezvousServer(port);
        server.start();
        System.out.println("P2P rendezvous + relay server listening on TCP/UDP port " + server.port());
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        Thread.currentThread().join();
    }

    // ------------------------------------------------------------------ data

    private static final class Room {
        final String code;
        final String tokenHex;
        final List<InetSocketAddress> hostCandidates;
        volatile Member host;
        final Map<Long, Member> guests = new ConcurrentHashMap<>();
        volatile long lastActive = System.currentTimeMillis();

        Room(String code, String tokenHex, List<InetSocketAddress> hostCandidates) {
            this.code = code;
            this.tokenHex = tokenHex;
            this.hostCandidates = hostCandidates;
        }

        void touch() {
            lastActive = System.currentTimeMillis();
        }
    }

    private static final class Member {
        final long id;
        final List<InetSocketAddress> candidates;
        volatile SocketAddress udpAddr;
        volatile long lastSeen;

        Member(long id, List<InetSocketAddress> candidates) {
            this.id = id;
            this.candidates = candidates;
        }
    }

    private static int readInt(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16) | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    private static long readLong(byte[] b, int off) {
        return ((long) (b[off] & 0xFF) << 56) | ((long) (b[off + 1] & 0xFF) << 48) | ((long) (b[off + 2] & 0xFF) << 40)
                | ((long) (b[off + 3] & 0xFF) << 32) | ((long) (b[off + 4] & 0xFF) << 24) | ((long) (b[off + 5] & 0xFF) << 16)
                | ((long) (b[off + 6] & 0xFF) << 8) | (long) (b[off + 7] & 0xFF);
    }
}
