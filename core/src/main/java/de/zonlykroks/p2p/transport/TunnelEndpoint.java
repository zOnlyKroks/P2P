package de.zonlykroks.p2p.transport;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedSelectorException;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Owns one UDP socket and multiplexes reliable {@link Connection}s over it.
 *
 * <p>Wire formats (big endian):</p>
 * <pre>
 * tunnel packet:  int magic('P2P1') | byte kind | long connId | body
 *   HELLO / HELLO_ACK body: 16 byte room token
 *   DATA / ACK body: int seq | int ack | int sack | int window | byte flags | short len | payload
 *   RESET body: empty
 * relay request (client -&gt; server): int magic('P2PQ') | 8 byte room tag | 16 byte token | long target member | tunnel packet
 * relay forward (server -&gt; client): int magic('P2PR') | long source member | tunnel packet
 * </pre>
 */
public final class TunnelEndpoint implements AutoCloseable {

    public static final int MAGIC_TUNNEL = 0x50325031; // P2P1
    public static final int MAGIC_RELAY_REQ = 0x50325051; // P2PQ
    public static final int MAGIC_RELAY_FWD = 0x50325052; // P2PR

    public static final byte KIND_HELLO = 1;
    public static final byte KIND_HELLO_ACK = 2;
    public static final byte KIND_DATA = 3;
    public static final byte KIND_ACK = 4;
    public static final byte KIND_RESET = 5;

    public static final int FLAG_FIN = 1;
    public static final int MSS = 1150;
    public static final int HEADER_LEN = 32;
    public static final long KEEPALIVE_INTERVAL_MS = 5_000;
    public static final long IDLE_TIMEOUT_MS = 30_000;

    private static final byte[] EMPTY = new byte[0];
    // Test hook: simulate packet loss on outgoing UDP packets (-Dp2p.simulateLoss=0.05).
    private static final double SIMULATED_LOSS = Double.parseDouble(System.getProperty("p2p.simulateLoss", "0"));

    private final DatagramChannel channel;
    private final Selector selector;
    private final Thread ioThread;
    private final byte[] token;
    private final byte[] roomTag;

    private final Map<Long, Connection> connections = new ConcurrentHashMap<>();

    private volatile boolean running = true;
    private volatile InetSocketAddress relayServerAddr;
    private volatile Consumer<Connection> connectionListener;
    private volatile Consumer<String> peerMessageListener;
    private volatile Consumer<String> logListener;

    public TunnelEndpoint(byte[] token, String roomCode) throws IOException {
        if (token == null || token.length != 16) throw new IllegalArgumentException("token must be 16 bytes");
        this.token = token.clone();
        this.roomTag = new byte[8];
        byte[] roomBytes = roomCode.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(roomBytes, 0, this.roomTag, 0, Math.min(roomBytes.length, 8));

        this.channel = DatagramChannel.open();
        this.channel.configureBlocking(false);
        this.channel.bind(new InetSocketAddress(0));
        this.channel.setOption(java.net.StandardSocketOptions.SO_RCVBUF, 1 << 20);
        this.channel.setOption(java.net.StandardSocketOptions.SO_SNDBUF, 1 << 20);
        this.selector = Selector.open();
        this.channel.register(selector, SelectionKey.OP_READ);
        this.ioThread = new Thread(this::loop, "p2p-transport-io");
        this.ioThread.setDaemon(true);
    }

    public void start() {
        ioThread.start();
    }

    public int localPort() {
        try {
            return channel.getLocalAddress() instanceof InetSocketAddress isa ? isa.getPort() : -1;
        } catch (IOException e) {
            return -1;
        }
    }

    public void setRelayServer(InetSocketAddress relayServer) {
        this.relayServerAddr = relayServer;
    }

    public void setConnectionListener(Consumer<Connection> listener) {
        this.connectionListener = listener;
    }

    public void setPeerMessageListener(Consumer<String> listener) {
        this.peerMessageListener = listener;
    }

    public void setLogListener(Consumer<String> listener) {
        this.logListener = listener;
    }

    private void log(String message) {
        Consumer<String> l = logListener;
        if (l != null) l.accept(message);
    }

    // ------------------------------------------------------------------ connection management

    public Connection openInitiatorDirect(long connId) {
        Connection c = new Connection(this, connId, true);
        Connection existing = connections.putIfAbsent(connId, c);
        if (existing != null) throw new IllegalStateException("connection id collision");
        return c;
    }

    public Connection openInitiatorRelay(long connId, long targetMember) {
        Connection c = new Connection(this, connId, true);
        c.relay = true;
        c.relayPeerMember = targetMember;
        Connection existing = connections.putIfAbsent(connId, c);
        if (existing != null) throw new IllegalStateException("connection id collision");
        return c;
    }

    /** Sends a direct HELLO probe for a pending direct initiator to one candidate address. */
    public void sendHelloProbe(Connection c, InetSocketAddress target) {
        byte[] pkt = buildHelloPacket(c.connId, KIND_HELLO);
        sendDirect(pkt, target);
        c.lastSent = System.currentTimeMillis();
    }

    private byte[] buildHelloPacket(long connId, byte kind) {
        byte[] pkt = new byte[13 + 16];
        putInt(pkt, 0, MAGIC_TUNNEL);
        pkt[4] = kind;
        putLong(pkt, 5, connId);
        System.arraycopy(token, 0, pkt, 13, 16);
        return pkt;
    }

    void sendHello(Connection c, InetSocketAddress directTarget) {
        byte[] pkt = buildHelloPacket(c.connId, KIND_HELLO);
        if (directTarget != null) {
            sendDirect(pkt, directTarget);
            c.lastSent = System.currentTimeMillis();
        } else {
            transmit(c, pkt);
        }
    }

    private void sendHelloAck(Connection c) {
        transmit(c, buildHelloPacket(c.connId, KIND_HELLO_ACK));
    }

    void sendAck(Connection c) {
        byte[] pkt = new byte[HEADER_LEN];
        buildStreamHeader(c, pkt, KIND_ACK, 0, 0);
        transmit(c, pkt);
    }

    void sendData(Connection c, Connection.Sent s) {
        byte[] pkt = new byte[HEADER_LEN + s.payload.length];
        buildStreamHeader(c, pkt, KIND_DATA, s.seq, s.fin ? FLAG_FIN : 0);
        putShort(pkt, 30, s.payload.length);
        if (s.payload.length > 0) System.arraycopy(s.payload, 0, pkt, HEADER_LEN, s.payload.length);
        transmit(c, pkt);
        c.lastSent = System.currentTimeMillis();
    }

    private void buildStreamHeader(Connection c, byte[] pkt, byte kind, int seq, int flags) {
        putInt(pkt, 0, MAGIC_TUNNEL);
        pkt[4] = kind;
        putLong(pkt, 5, c.connId);
        putInt(pkt, 13, seq);
        putInt(pkt, 17, c.recvNext());
        putInt(pkt, 21, c.sackBits());
        putInt(pkt, 25, c.advertisedWindow());
        pkt[29] = (byte) flags;
    }

    private void transmit(Connection c, byte[] pkt) {
        if (c.relay) {
            sendRelay(pkt, c.relayPeerMember);
            c.lastSent = System.currentTimeMillis();
        } else if (c.directRemote != null) {
            sendDirect(pkt, c.directRemote);
            c.lastSent = System.currentTimeMillis();
        }
    }

    private void sendDirect(byte[] pkt, SocketAddress addr) {
        if (addr == null) return;
        if (SIMULATED_LOSS > 0 && java.util.concurrent.ThreadLocalRandom.current().nextDouble() < SIMULATED_LOSS) return;
        try {
            channel.send(ByteBuffer.wrap(pkt), addr);
        } catch (IOException e) {
            log("UDP send failed: " + e.getMessage());
        }
    }

    private void sendRelay(byte[] payload, long targetMember) {
        InetSocketAddress srv = relayServerAddr;
        if (srv == null || targetMember < 0) return;
        if (SIMULATED_LOSS > 0 && java.util.concurrent.ThreadLocalRandom.current().nextDouble() < SIMULATED_LOSS) return;
        ByteBuffer buf = ByteBuffer.allocate(4 + 8 + 16 + 8 + payload.length);
        buf.putInt(MAGIC_RELAY_REQ);
        buf.put(roomTag, 0, 8);
        buf.put(token, 0, 16);
        buf.putLong(targetMember);
        buf.put(payload);
        buf.flip();
        try {
            channel.send(buf, srv);
        } catch (IOException e) {
            log("relay send failed: " + e.getMessage());
        }
    }

    /** Sends a plain text control message (rendezvous BIND/registration) from the same UDP socket. */
    public void sendText(String line, InetSocketAddress address) {
        if (address == null) return;
        try {
            channel.send(ByteBuffer.wrap(line.getBytes(StandardCharsets.US_ASCII)), address);
        } catch (IOException e) {
            log("control send failed: " + e.getMessage());
        }
    }

    public void closeConnection(Connection c, boolean sendReset) {
        if (sendReset && !c.dead && !c.reset) {
            byte[] pkt = new byte[13];
            putInt(pkt, 0, MAGIC_TUNNEL);
            pkt[4] = KIND_RESET;
            putLong(pkt, 5, c.connId);
            transmit(c, pkt);
        }
        c.reset = true;
        c.dead = true;
        removeDead(c);
    }

    void removeDead(Connection c) {
        connections.remove(c.connId, c);
        c.dead = true;
        synchronized (c) {
            c.notifyAll();
        }
    }

    public void wakeup() {
        selector.wakeup();
    }

    // ------------------------------------------------------------------ send queue

    void flushSend(Connection c, long now) {
        c.flushSend(now);
    }

    // ------------------------------------------------------------------ receive path

    private void loop() {
        ByteBuffer buf = ByteBuffer.allocate(4096);
        while (running) {
            try {
                selector.select(10);
                Iterator<SelectionKey> it = selector.selectedKeys().iterator();
                while (it.hasNext()) {
                    SelectionKey key = it.next();
                    it.remove();
                    if (key.isValid() && key.isReadable()) {
                        drainReceive(buf);
                    }
                }
            } catch (ClosedSelectorException e) {
                break;
            } catch (IOException e) {
                if (running) log("UDP receive error: " + e.getMessage());
            }

            long now = System.currentTimeMillis();
            List<Connection> snapshot = new ArrayList<>(connections.values());
            for (Connection c : snapshot) {
                boolean alive;
                try {
                    alive = c.tick(now);
                } catch (RuntimeException e) {
                    log("connection error: " + e);
                    alive = false;
                }
                if (!alive) removeDead(c);
            }
        }

        // Send resets on shutdown
        for (Connection c : new ArrayList<>(connections.values())) {
            closeConnection(c, true);
        }
        try {
            selector.close();
        } catch (IOException ignored) {
        }
        try {
            channel.close();
        } catch (IOException ignored) {
        }
    }

    private void drainReceive(ByteBuffer buf) {
        while (running) {
            buf.clear();
            SocketAddress src;
            try {
                src = channel.receive(buf);
            } catch (IOException e) {
                return;
            }
            if (src == null) return;
            buf.flip();
            int len = buf.remaining();
            if (len <= 0) continue;
            byte[] data = new byte[len];
            buf.get(data);
            try {
                handleDatagram(data, src);
            } catch (RuntimeException e) {
                log("dropped malformed datagram: " + e);
            }
        }
    }

    private void handleDatagram(byte[] data, SocketAddress src) {
        if (data.length >= 4) {
            int magic = readInt(data, 0);
            if (magic == MAGIC_TUNNEL) {
                handleTunnel(data, src, false, -1);
                return;
            }
            if (magic == MAGIC_RELAY_FWD) {
                InetSocketAddress srv = relayServerAddr;
                if (srv != null && srv.equals(src) && data.length >= 12) {
                    long srcMember = readLong(data, 4);
                    byte[] inner = Arrays.copyOfRange(data, 12, data.length);
                    handleTunnel(inner, null, true, srcMember);
                }
                return;
            }
            if (magic == MAGIC_RELAY_REQ) {
                return; // clients do not serve relay requests
            }
        }
        // Text control message from rendezvous server
        String text = new String(data, StandardCharsets.US_ASCII);
        if (text.startsWith("PEER ")) {
            Consumer<String> listener = peerMessageListener;
            if (listener != null) listener.accept(text);
        }
    }

    private void handleTunnel(byte[] data, SocketAddress src, boolean fromRelay, long relaySrcMember) {
        if (data.length < 13) return;
        if (readInt(data, 0) != MAGIC_TUNNEL) return;
        int kind = data[4] & 0xFF;
        long connId = readLong(data, 5);
        long now = System.currentTimeMillis();

        switch (kind) {
            case KIND_HELLO -> handleHello(data, src, fromRelay, relaySrcMember, connId, now);
            case KIND_HELLO_ACK -> handleHelloAck(data, src, fromRelay, relaySrcMember, connId, now);
            case KIND_DATA, KIND_ACK -> handleStream(data, src, fromRelay, relaySrcMember, connId, kind, now);
            case KIND_RESET -> {
                Connection c = connections.get(connId);
                if (c == null || !sourceMatches(c, src, fromRelay, relaySrcMember)) return;
                closeConnection(c, false);
            }
            default -> {
            }
        }
    }

    private boolean sourceMatches(Connection c, SocketAddress src, boolean fromRelay, long relaySrcMember) {
        if (fromRelay) {
            return c.relay && c.relayPeerMember == relaySrcMember;
        }
        if (c.relay) return false;
        return c.directRemote != null && c.directRemote.equals(src);
    }

    private boolean tokenMatches(byte[] data, int offset) {
        if (data.length < offset + 16) return false;
        byte[] received = Arrays.copyOfRange(data, offset, offset + 16);
        return MessageDigest.isEqual(received, token);
    }

    private void handleHello(byte[] data, SocketAddress src, boolean fromRelay, long relaySrcMember, long connId, long now) {
        if (!tokenMatches(data, 13)) return;
        Connection c = connections.get(connId);
        boolean created = false;
        if (c == null) {
            c = new Connection(this, connId, false);
            if (fromRelay) {
                if (relaySrcMember < 0) return;
                c.relay = true;
                c.relayPeerMember = relaySrcMember;
            } else {
                c.directRemote = (InetSocketAddress) src;
            }
            c.open = true;
            connections.put(connId, c);
            created = true;
        } else {
            if (!sourceMatches(c, src, fromRelay, relaySrcMember)) return;
            c.open = true;
        }
        c.lastHeard = now;
        sendHelloAck(c);
        if (created) {
            Consumer<Connection> listener = connectionListener;
            if (listener != null) {
                try {
                    listener.accept(c);
                } catch (RuntimeException e) {
                    log("connection listener failed: " + e);
                }
            }
        }
    }

    private void handleHelloAck(byte[] data, SocketAddress src, boolean fromRelay, long relaySrcMember, long connId, long now) {
        if (!tokenMatches(data, 13)) return;
        Connection c = connections.get(connId);
        if (c == null || !c.initiator || c.open || c.dead) return;
        if (fromRelay) {
            if (!c.relay || c.relayPeerMember != relaySrcMember) return;
        } else {
            if (c.relay) return;
            if (c.directRemote != null && !c.directRemote.equals(src)) return;
            c.directRemote = (InetSocketAddress) src;
        }
        c.open = true;
        c.lastHeard = now;
        if (c.openNotified.compareAndSet(false, true)) {
            synchronized (c) {
                c.notifyAll();
            }
        }
    }

    private void handleStream(byte[] data, SocketAddress src, boolean fromRelay, long relaySrcMember, long connId, int kind, long now) {
        if (data.length < HEADER_LEN) return;
        Connection c = connections.get(connId);
        if (c == null || !c.open || c.dead) return;
        if (!sourceMatches(c, src, fromRelay, relaySrcMember)) return;

        int seq = readInt(data, 13);
        int ack = readInt(data, 17);
        int sack = readInt(data, 21);
        int window = readInt(data, 25);
        int flags = data[29] & 0xFF;
        int payloadLen = readShort(data, 30);
        if (payloadLen < 0 || HEADER_LEN + payloadLen > data.length) return;

        c.lastHeard = now;

        if (kind == KIND_DATA) {
            boolean fin = (flags & FLAG_FIN) != 0;
            if (payloadLen > 0 || fin) {
                byte[] payload = payloadLen > 0 ? Arrays.copyOfRange(data, HEADER_LEN, HEADER_LEN + payloadLen) : EMPTY;
                c.onData(seq, flags, payload, now);
            }
        }
        c.onAck(ack, sack, window, now);
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void close() {
        if (!running) return;
        running = false;
        selector.wakeup();
        try {
            ioThread.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ------------------------------------------------------------------ byte helpers

    static void putInt(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    static void putShort(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 8);
        b[off + 1] = (byte) v;
    }

    static void putLong(byte[] b, int off, long v) {
        b[off] = (byte) (v >>> 56);
        b[off + 1] = (byte) (v >>> 48);
        b[off + 2] = (byte) (v >>> 40);
        b[off + 3] = (byte) (v >>> 32);
        b[off + 4] = (byte) (v >>> 24);
        b[off + 5] = (byte) (v >>> 16);
        b[off + 6] = (byte) (v >>> 8);
        b[off + 7] = (byte) v;
    }

    static int readInt(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16) | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    static int readShort(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    static long readLong(byte[] b, int off) {
        return ((long) (b[off] & 0xFF) << 56) | ((long) (b[off + 1] & 0xFF) << 48) | ((long) (b[off + 2] & 0xFF) << 40)
                | ((long) (b[off + 3] & 0xFF) << 32) | ((long) (b[off + 4] & 0xFF) << 24) | ((long) (b[off + 5] & 0xFF) << 16)
                | ((long) (b[off + 6] & 0xFF) << 8) | (long) (b[off + 7] & 0xFF);
    }
}
