package de.zonlykroks.p2p.transport;

import de.zonlykroks.p2p.Codec;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.StandardProtocolFamily;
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
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Owns one UDP socket and multiplexes reliable {@link Connection}s over it.
 *
 * <p>All traffic is peer-to-peer; the socket only ever speaks directly to the remote peer address latched
 * during hole punching. Wire formats (big endian):</p>
 * <pre>
 * tunnel packet: int magic('P2P1') | byte kind | long connId | body
 *   HELLO / HELLO_ACK / PUNCH body: 16 byte room token
 *   DATA / ACK body: int seq | int ack | int sack | int window | byte flags | short len | payload
 *   RESET body: empty
 * </pre>
 */
public final class TunnelEndpoint implements AutoCloseable {

    public static final int MAGIC_TUNNEL = 0x50325031; // P2P1

    public static final byte KIND_HELLO = 1;
    public static final byte KIND_HELLO_ACK = 2;
    public static final byte KIND_DATA = 3;
    public static final byte KIND_ACK = 4;
    public static final byte KIND_RESET = 5;
    /** Hole-punching probe: opens NAT mappings on both sides without allocating connection state. */
    public static final byte KIND_PUNCH = 6;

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

    private final Map<Long, Connection> connections = new ConcurrentHashMap<>();

    private volatile boolean running = true;
    private volatile Consumer<Connection> connectionListener;
    private volatile Consumer<InetSocketAddress> punchListener;
    private volatile Consumer<String> logListener;
    private volatile BiConsumer<byte[], InetSocketAddress> foreignListener;

    public TunnelEndpoint(byte[] token) throws IOException {
        if (token == null || token.length != 16) throw new IllegalArgumentException("token must be 16 bytes");
        this.token = token.clone();

        this.channel = openDualStackChannel();
        this.channel.configureBlocking(false);
        this.channel.bind(new InetSocketAddress(0));
        this.channel.setOption(java.net.StandardSocketOptions.SO_RCVBUF, 1 << 20);
        this.channel.setOption(java.net.StandardSocketOptions.SO_SNDBUF, 1 << 20);
        this.selector = Selector.open();
        this.channel.register(selector, SelectionKey.OP_READ);
        this.ioThread = new Thread(this::loop, "p2p-transport-io");
        this.ioThread.setDaemon(true);
    }

    /**
     * Opens an IPv6 socket that also accepts IPv4 (dual-stack) when the platform supports it, so a single
     * UDP port can serve IPv4 and IPv6 candidates at the same time.
     */
    private static DatagramChannel openDualStackChannel() throws IOException {
        try {
            return DatagramChannel.open(StandardProtocolFamily.INET6);
        } catch (IOException | UnsupportedOperationException e) {
            return DatagramChannel.open();
        }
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

    public void setConnectionListener(Consumer<Connection> listener) {
        this.connectionListener = listener;
    }

    /** Called when a valid hole-punching probe arrives from a remote peer candidate. */
    public void setPunchListener(Consumer<InetSocketAddress> listener) {
        this.punchListener = listener;
    }

    public void setLogListener(Consumer<String> listener) {
        this.logListener = listener;
    }

    /**
     * Receives datagrams that are not tunnel packets (e.g. STUN answers to {@link #sendRaw}). Called on the IO
     * thread; pass null to stop. Used only during public address discovery.
     */
    public void setForeignDatagramListener(BiConsumer<byte[], InetSocketAddress> listener) {
        this.foreignListener = listener;
    }

    /** Sends an arbitrary datagram from the tunnel socket, so its reply reveals this socket's NAT mapping. */
    public void sendRaw(byte[] datagram, InetSocketAddress target) {
        sendDirect(datagram, target);
    }

    private void log(String message) {
        Consumer<String> l = logListener;
        if (l != null) l.accept(message);
    }

    // ------------------------------------------------------------------ connection management

    public Connection openInitiator(long connId, long guestId) {
        Connection c = new Connection(this, connId, guestId, true);
        Connection existing = connections.putIfAbsent(connId, c);
        if (existing != null) throw new IllegalStateException("connection id collision");
        return c;
    }

    /** Sends a direct HELLO probe for a pending initiator to one candidate address. */
    public void sendHelloProbe(Connection c, InetSocketAddress target) {
        byte[] pkt = buildControlPacket(c.connId, KIND_HELLO, c.guestId);
        sendDirect(pkt, target);
        c.lastSent = System.currentTimeMillis();
    }

    /** Sends a token-authenticated hole-punching probe from our tunnel socket to a candidate. */
    public void sendPunch(InetSocketAddress target) {
        if (target == null) return;
        sendDirect(buildControlPacket(0, KIND_PUNCH, 0), target);
    }

    private byte[] buildControlPacket(long connId, byte kind, long guestId) {
        boolean punch = kind == KIND_PUNCH;
        byte[] pkt = new byte[punch ? 13 + 16 : 13 + 16 + 8];
        putInt(pkt, 0, MAGIC_TUNNEL);
        pkt[4] = kind;
        putLong(pkt, 5, connId);
        System.arraycopy(token, 0, pkt, 13, 16);
        if (!punch) putLong(pkt, 29, guestId);
        return pkt;
    }

    private void sendHelloAck(Connection c) {
        byte[] pkt = buildControlPacket(c.connId, KIND_HELLO_ACK, c.guestId);
        if (c.directRemote != null) sendDirect(pkt, c.directRemote);
    }

    /** Aborts every active connection belonging to the given guest (used when the host removes a friend). */
    public void closeConnectionsForGuest(long guestId) {
        if (guestId == 0) return;
        for (Connection c : new ArrayList<>(connections.values())) {
            if (c.guestId == guestId) {
                closeConnection(c, true);
            }
        }
    }

    /** Number of currently open tunnel connections belonging to a guest (used for live online state). */
    public int openConnectionCount(long guestId) {
        if (guestId == 0) return 0;
        int count = 0;
        for (Connection c : connections.values()) {
            if (c.guestId == guestId && c.open && !c.dead && !c.reset) count++;
        }
        return count;
    }

    void sendAck(Connection c) {
        byte[] pkt = new byte[HEADER_LEN];
        buildStreamHeader(c, pkt, KIND_ACK, 0, 0);
        if (c.directRemote != null) sendDirect(pkt, c.directRemote);
    }

    void sendData(Connection c, Connection.Sent s) {
        byte[] pkt = new byte[HEADER_LEN + s.payload.length];
        buildStreamHeader(c, pkt, KIND_DATA, s.seq, s.fin ? FLAG_FIN : 0);
        putShort(pkt, 30, s.payload.length);
        if (s.payload.length > 0) System.arraycopy(s.payload, 0, pkt, HEADER_LEN, s.payload.length);
        if (c.directRemote != null) sendDirect(pkt, c.directRemote);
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

    private void sendDirect(byte[] pkt, SocketAddress addr) {
        if (addr == null) return;
        if (SIMULATED_LOSS > 0 && java.util.concurrent.ThreadLocalRandom.current().nextDouble() < SIMULATED_LOSS) return;
        try {
            channel.send(ByteBuffer.wrap(pkt), addr);
        } catch (IOException e) {
            log("UDP send failed: " + e.getMessage());
        }
    }

    public void closeConnection(Connection c, boolean sendReset) {
        if (sendReset && !c.dead && !c.reset && c.directRemote != null) {
            byte[] pkt = new byte[13];
            putInt(pkt, 0, MAGIC_TUNNEL);
            pkt[4] = KIND_RESET;
            putLong(pkt, 5, c.connId);
            sendDirect(pkt, c.directRemote);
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
        if (data.length >= 4 && readInt(data, 0) == MAGIC_TUNNEL) {
            handleTunnel(data, src);
            return;
        }
        BiConsumer<byte[], InetSocketAddress> listener = foreignListener;
        if (listener != null && src instanceof InetSocketAddress srcAddr) {
            try {
                listener.accept(data, srcAddr);
            } catch (RuntimeException e) {
                log("foreign datagram listener failed: " + e);
            }
        }
        // Anything else is ignored: only peers (and STUN servers during discovery) talk to this socket.
    }

    private void handleTunnel(byte[] data, SocketAddress src) {
        if (data.length < 13) return;
        if (readInt(data, 0) != MAGIC_TUNNEL) return;
        int kind = data[4] & 0xFF;
        long connId = readLong(data, 5);
        long now = System.currentTimeMillis();

        switch (kind) {
            case KIND_PUNCH -> {
                // Receiving a valid punch packet opens our NAT mapping toward src; notify listeners (e.g. the
                // guest UI waits for the host's punch before telling Minecraft to connect). Never reply here.
                if (tokenMatches(data, 13) && src instanceof InetSocketAddress srcAddr) {
                    Consumer<InetSocketAddress> listener = punchListener;
                    if (listener != null) {
                        try {
                            listener.accept(srcAddr);
                        } catch (RuntimeException e) {
                            log("punch listener failed: " + e);
                        }
                    }
                }
            }
            case KIND_HELLO -> handleHello(data, src, connId, now);
            case KIND_HELLO_ACK -> handleHelloAck(data, src, connId, now);
            case KIND_DATA, KIND_ACK -> handleStream(data, src, connId, kind, now);
            case KIND_RESET -> {
                Connection c = connections.get(connId);
                if (c == null || !(src instanceof InetSocketAddress)) return;
                if (c.directRemote != null && !Codec.sameAddress(c.directRemote, src)) return;
                closeConnection(c, false);
            }
            default -> {
            }
        }
    }

    private boolean tokenMatches(byte[] data, int offset) {
        if (data.length < offset + 16) return false;
        byte[] received = Arrays.copyOfRange(data, offset, offset + 16);
        return MessageDigest.isEqual(received, token);
    }

    private void handleHello(byte[] data, SocketAddress src, long connId, long now) {
        if (data.length < 13 + 16 + 8) return;
        if (!tokenMatches(data, 13)) return;
        if (!(src instanceof InetSocketAddress)) return;
        long guestId = readLong(data, 29);
        Connection c = connections.get(connId);
        boolean created = false;
        if (c == null) {
            c = new Connection(this, connId, guestId, false);
            c.directRemote = (InetSocketAddress) src;
            c.open = true;
            connections.put(connId, c);
            created = true;
        } else {
            if (c.guestId != guestId) return;
            c.directRemote = (InetSocketAddress) src;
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

    private void handleHelloAck(byte[] data, SocketAddress src, long connId, long now) {
        if (data.length < 13 + 16 + 8) return;
        if (!tokenMatches(data, 13)) return;
        long guestId = readLong(data, 29);
        Connection c = connections.get(connId);
        if (c == null || !c.initiator || c.open || c.dead) return;
        if (c.guestId != guestId) return;
        if (!(src instanceof InetSocketAddress)) return;
        if (c.directRemote != null && !Codec.sameAddress(c.directRemote, src)) return;
        c.directRemote = (InetSocketAddress) src;
        c.open = true;
        c.lastHeard = now;
        if (c.openNotified.compareAndSet(false, true)) {
            synchronized (c) {
                c.notifyAll();
            }
        }
    }

    private void handleStream(byte[] data, SocketAddress src, long connId, int kind, long now) {
        if (data.length < HEADER_LEN) return;
        Connection c = connections.get(connId);
        if (c == null || !c.open || c.dead) return;
        if (!(src instanceof InetSocketAddress srcAddr)) return;
        // Allow endpoint roaming: if a valid packet for this connection arrives from a different address
        // (multi-homed hosts, NAT rebinding), latch the new path instead of black-holing the stream.
        if (!Codec.sameAddress(c.directRemote, src)) {
            c.directRemote = srcAddr;
        }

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
