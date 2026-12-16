package de.zonlykroks.p2p.transport;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A single reliable, ordered byte stream carried over UDP by {@link TunnelEndpoint}.
 *
 * <p>One connection is created per proxied TCP connection. The protocol is a compact selective-repeat
 * ARQ: segment sequence numbers, cumulative ACK plus a 32 bit SACK mask, RTT based retransmission
 * timeout, AIMD congestion window and receiver advertised flow-control window.</p>
 */
public final class Connection {

    static final int RECV_WINDOW = 256;
    static final long MAX_PENDING_BYTES = 2L * 1024 * 1024;

    private static final byte[] EMPTY = new byte[0];

    final TunnelEndpoint endpoint;
    final long connId;
    final boolean initiator;

    // Path state
    volatile boolean relay;
    volatile long relayPeerMember = -1;
    volatile InetSocketAddress directRemote;
    volatile boolean open;
    volatile boolean dead;
    volatile boolean reset;

    // Handshake / liveness
    long lastHelloSent;
    volatile long lastHeard;
    volatile long lastSent;
    final AtomicBoolean openNotified = new AtomicBoolean();

    // Receiver
    private int recvNext;
    private final TreeMap<Integer, Incoming> incoming = new TreeMap<>();
    private final ArrayDeque<byte[]> delivered = new ArrayDeque<>();
    private int deliveredOffset;
    private boolean inputClosed;
    private boolean finReceived;

    // Sender
    private final ArrayDeque<byte[]> pending = new ArrayDeque<>();
    private int pendingOffset;
    private long pendingBytes;
    private int nextSeq;
    private final TreeMap<Integer, Sent> unacked = new TreeMap<>();
    private boolean finQueued;
    private boolean finAdded;
    private double cwnd = 16.0;
    private double ssthresh = 128.0;
    private int peerWindow = RECV_WINDOW;
    private int peerAck;
    private int dupAcks;
    private long srtt = -1;
    private long rttvar;
    private long rto = 300;
    private boolean retireRequested;
    private long retireAt;

    private final InputStream inputStream = new InputStream() {
        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : (one[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            return Connection.this.read(b, off, len);
        }

        @Override
        public void close() {
            closeNow();
        }
    };

    private final OutputStream outputStream = new OutputStream() {
        @Override
        public void write(int b) throws IOException {
            Connection.this.write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            Connection.this.write(b, off, len);
        }

        @Override
        public void close() {
            queueFin();
        }
    };

    Connection(TunnelEndpoint endpoint, long connId, boolean initiator) {
        this.endpoint = endpoint;
        this.connId = connId;
        this.initiator = initiator;
        this.lastHeard = System.currentTimeMillis();
    }

    public long connId() {
        return connId;
    }

    public boolean isRelay() {
        return relay;
    }

    public boolean isOpen() {
        return open && !dead && !reset;
    }

    public boolean isDead() {
        return dead || reset;
    }

    public InetSocketAddress directRemote() {
        return directRemote;
    }

    public InputStream getInputStream() {
        return inputStream;
    }

    public OutputStream getOutputStream() {
        return outputStream;
    }

    // ------------------------------------------------------------------ writing

    public void write(byte[] data, int off, int len) throws IOException {
        if (len == 0) return;
        synchronized (this) {
            while (pendingBytes > MAX_PENDING_BYTES && !dead && !reset) {
                try {
                    wait(20);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted");
                }
            }
            if (dead || reset) throw new IOException("connection closed");
            byte[] copy = Arrays.copyOfRange(data, off, off + len);
            pending.add(copy);
            pendingBytes += copy.length;
        }
        endpoint.wakeup();
    }

    /** Marks the end of the outbound byte stream (reliable FIN, sent after all pending data). */
    public void queueFin() {
        synchronized (this) {
            if (finQueued || dead || reset) return;
            finQueued = true;
        }
        endpoint.wakeup();
    }

    /** Graceful close: flushes outstanding data, exchanges FIN and lets the peer stop the connection. */
    public void retire() {
        synchronized (this) {
            if (retireRequested) return;
            retireRequested = true;
            retireAt = System.currentTimeMillis() + 5000;
            if (!dead && !reset) finQueued = true;
        }
        endpoint.wakeup();
    }

    /** Immediately aborts the connection and notifies the peer with a RESET. */
    public void closeNow() {
        endpoint.closeConnection(this, true);
    }

    // ------------------------------------------------------------------ reading

    private int read(byte[] b, int off, int len) throws IOException {
        if (len == 0) return 0;
        synchronized (this) {
            while (delivered.isEmpty() && !inputClosed) {
                if (dead || reset) return -1;
                try {
                    wait(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted");
                }
            }
            if (delivered.isEmpty()) return -1;
            int written = 0;
            while (written < len && !delivered.isEmpty()) {
                byte[] head = delivered.peek();
                int avail = head.length - deliveredOffset;
                int take = Math.min(avail, len - written);
                System.arraycopy(head, deliveredOffset, b, off + written, take);
                deliveredOffset += take;
                written += take;
                if (deliveredOffset >= head.length) {
                    delivered.remove();
                    deliveredOffset = 0;
                }
            }
            return written;
        }
    }

    /** Called on the IO thread when a DATA segment arrives. */
    void onData(int seq, int flags, byte[] payload, long now) {
        boolean fin = (flags & TunnelEndpoint.FLAG_FIN) != 0;
        synchronized (this) {
            if (dead || reset) return;
            if (seq >= recvNext && seq < recvNext + RECV_WINDOW && !incoming.containsKey(seq)) {
                incoming.put(seq, new Incoming(payload, fin));
                drainIncomingLocked();
            }
        }
        endpoint.sendAck(this);
    }

    private void drainIncomingLocked() {
        Incoming in;
        while (!inputClosed && (in = incoming.remove(recvNext)) != null) {
            recvNext++;
            if (in.payload.length > 0) {
                delivered.add(in.payload);
            }
            if (in.fin) {
                inputClosed = true;
                finReceived = true;
                break; // anything after FIN is irrelevant
            }
        }
        notifyAll();
    }

    synchronized int recvNext() {
        return recvNext;
    }

    synchronized int sackBits() {
        int bits = 0;
        for (int i = 0; i < 32; i++) {
            if (incoming.containsKey(recvNext + i)) bits |= (1 << i);
        }
        return bits;
    }

    synchronized int advertisedWindow() {
        return Math.max(0, RECV_WINDOW - incoming.size());
    }

    // ------------------------------------------------------------------ acknowledgements

    /** Called on the IO thread when an ACK/DATA acknowledgement arrives from the peer. */
    void onAck(int ack, int sack, int window, long now) {
        Sent fastRetransmit = null;
        synchronized (this) {
            if (dead || reset) return;
            peerWindow = Math.max(0, window);
            boolean advanced = false;
            int newlyAcked = 0;

            if (ack > peerAck) {
                advanced = true;
                TreeMap<Integer, Sent> old = new TreeMap<>();
                java.util.NavigableMap<Integer, Sent> head = unacked.headMap(ack, false);
                old.putAll(head);
                head.clear();
                for (Sent s : old.values()) {
                    newlyAcked++;
                    if (s.retransmits == 0) sampleRttLocked(now - s.firstSentAt);
                }
                peerAck = ack;
            }

            for (int i = 0; i < 32; i++) {
                if ((sack & (1 << i)) != 0) {
                    Sent removed = unacked.remove(ack + i);
                    if (removed != null) {
                        newlyAcked++;
                        if (removed.retransmits == 0) sampleRttLocked(now - removed.firstSentAt);
                    }
                }
            }

            if (newlyAcked > 0) {
                if (cwnd < ssthresh) {
                    cwnd += newlyAcked;
                } else {
                    cwnd += newlyAcked / Math.max(1.0, cwnd);
                }
                cwnd = Math.min(512.0, cwnd);
                dupAcks = 0;
                notifyAll();
            } else if (!advanced && ack == peerAck) {
                dupAcks++;
                if (dupAcks == 3 && !unacked.isEmpty()) {
                    fastRetransmit = unacked.firstEntry().getValue();
                    fastRetransmit.retransmits++;
                    fastRetransmit.sentAt = now;
                }
            }
        }
        if (fastRetransmit != null) {
            endpoint.sendData(this, fastRetransmit);
        }
    }

    private void sampleRttLocked(long sample) {
        if (sample < 0) sample = 0;
        if (srtt < 0) {
            srtt = sample;
            rttvar = sample / 2;
        } else {
            long diff = Math.abs(srtt - sample);
            rttvar = (3 * rttvar + diff) / 4;
            srtt = (7 * srtt + sample) / 8;
        }
        rto = Math.max(150, Math.min(3000, srtt + Math.max(50, 4 * rttvar)));
    }

    private long rtoFor(Sent s) {
        int shift = Math.min(s.retransmits, 4);
        return Math.min(5000, rto << shift);
    }

    synchronized long rtoMillis() {
        return rto;
    }

    synchronized long srttMillis() {
        return srtt;
    }

    // ------------------------------------------------------------------ IO loop hooks

    private static final boolean DEBUG = Boolean.getBoolean("p2p.debug");
    private long lastDebug;

    /** Drives timers and returns true if the connection is still alive. Runs on the endpoint IO thread. */
    boolean tick(long now) {
        if (dead || reset) return false;
        if (DEBUG && now - lastDebug >= 1000) {
            lastDebug = now;
            synchronized (this) {
                System.err.println("[conn " + connId + (initiator ? " init" : " resp") + (relay ? " relay" : " direct")
                        + "] open=" + open + " cwnd=" + String.format("%.1f", cwnd) + " unacked=" + unacked.size()
                        + " pending=" + pendingBytes + " nextSeq=" + nextSeq + " peerAck=" + peerAck
                        + " peerWin=" + peerWindow + " recvNext=" + recvNext + " ooo=" + incoming.size()
                        + " delivered=" + delivered.size() + " finQ=" + finQueued + " finA=" + finAdded
                        + " rto=" + rto + " lastHeard=" + (now - lastHeard));
            }
        }

        if (initiator && !open && relay) {
            if (now - lastHelloSent >= 250) {
                lastHelloSent = now;
                endpoint.sendHello(this, null);
            }
        }

        if (now - lastHeard > TunnelEndpoint.IDLE_TIMEOUT_MS) {
            dead = true;
            return false;
        }

        Sent retransmit = null;
        synchronized (this) {
            if (!unacked.isEmpty()) {
                Sent first = unacked.firstEntry().getValue();
                if (now - first.sentAt > rtoFor(first)) {
                    cwnd = Math.max(4.0, cwnd / 2);
                    ssthresh = Math.max(4.0, cwnd);
                    first.retransmits++;
                    first.sentAt = now;
                    retransmit = first;
                }
            }
            if (retireRequested) {
                if (unacked.isEmpty() && (finAdded || !finQueued)) {
                    dead = true;
                } else if (now > retireAt) {
                    dead = true;
                }
            }
        }
        if (dead) return false;

        if (retransmit != null) {
            endpoint.sendData(this, retransmit);
        }

        endpoint.flushSend(this, now);

        boolean sendKeepalive;
        synchronized (this) {
            sendKeepalive = open && (now - lastSent > TunnelEndpoint.KEEPALIVE_INTERVAL_MS);
        }
        if (sendKeepalive) {
            endpoint.sendAck(this);
        }
        return true;
    }

    /** Called on the IO thread to segment and send pending data respecting windows. */
    void flushSend(long now) {
        while (true) {
            Sent toSend;
            synchronized (this) {
                if (dead || reset || !open) return;
                int limit = Math.min(Math.max(1, peerWindow), Math.max(4, (int) cwnd));
                if (unacked.size() >= limit) return;
                if (pendingBytes > 0) {
                    byte[] segment = takePendingLocked(TunnelEndpoint.MSS);
                    int seq = nextSeq++;
                    Sent sent = new Sent(seq, segment, false, now);
                    unacked.put(seq, sent);
                    toSend = sent;
                } else if (finQueued && !finAdded) {
                    int seq = nextSeq++;
                    Sent sent = new Sent(seq, EMPTY, true, now);
                    unacked.put(seq, sent);
                    finAdded = true;
                    toSend = sent;
                } else {
                    return;
                }
            }
            endpoint.sendData(this, toSend);
        }
    }

    private byte[] takePendingLocked(int max) {
        int take = (int) Math.min(max, pendingBytes);
        byte[] out = new byte[take];
        int written = 0;
        while (written < take) {
            byte[] head = pending.peek();
            int avail = head.length - pendingOffset;
            int n = Math.min(avail, take - written);
            System.arraycopy(head, pendingOffset, out, written, n);
            written += n;
            pendingOffset += n;
            if (pendingOffset >= head.length) {
                pending.remove();
                pendingOffset = 0;
            }
        }
        pendingBytes -= take;
        notifyAll();
        return out;
    }

    synchronized boolean hasPending() {
        return pendingBytes > 0;
    }

    static final class Incoming {
        final byte[] payload;
        final boolean fin;

        Incoming(byte[] payload, boolean fin) {
            this.payload = payload;
            this.fin = fin;
        }
    }

    static final class Sent {
        final int seq;
        final byte[] payload;
        final boolean fin;
        final long firstSentAt;
        long sentAt;
        int retransmits;

        Sent(int seq, byte[] payload, boolean fin, long now) {
            this.seq = seq;
            this.payload = payload;
            this.fin = fin;
            this.firstSentAt = now;
            this.sentAt = now;
        }
    }
}
