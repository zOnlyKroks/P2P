package de.zonlykroks.p2p.guest;

import de.zonlykroks.p2p.Codec;
import de.zonlykroks.p2p.control.ControlClient;
import de.zonlykroks.p2p.transport.Connection;
import de.zonlykroks.p2p.transport.StreamPump;
import de.zonlykroks.p2p.transport.TunnelEndpoint;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Guest side of the tunnel. It discovers the host through the rendezvous server, then exposes a
 * loopback TCP port. Every TCP connection accepted on that port is carried over a fresh punched
 * (or relayed) UDP tunnel connection to the host's "Open to LAN" port.
 */
public final class TunnelGuest implements AutoCloseable {

    public record HostInfo(long memberId, InetSocketAddress reflexive, List<InetSocketAddress> candidates) {
    }

    private final TunnelEndpoint endpoint;
    private final InetSocketAddress rendezvous;
    private final String room;
    private final String tokenHex;
    private final boolean forceRelay;
    private final Consumer<String> log;
    private final long guestMemberId;
    private final ServerSocket localServer;
    private final CountDownLatch hostLatch = new CountDownLatch(1);
    private volatile HostInfo hostInfo;
    private volatile boolean running = true;
    private Thread bindThread;
    private Thread acceptThread;
    private long lastConnectionWasRelay = -1;

    private TunnelGuest(TunnelEndpoint endpoint, InetSocketAddress rendezvous, String room, String tokenHex, boolean forceRelay,
                        Consumer<String> log, long guestMemberId, ServerSocket localServer) {
        this.endpoint = endpoint;
        this.rendezvous = rendezvous;
        this.room = room;
        this.tokenHex = tokenHex;
        this.forceRelay = forceRelay;
        this.log = log;
        this.guestMemberId = guestMemberId;
        this.localServer = localServer;
    }

    public static TunnelGuest connect(String room, byte[] token, InetSocketAddress rendezvous, boolean forceRelay, Consumer<String> log) throws IOException {
        TunnelEndpoint endpoint = new TunnelEndpoint(token, room);
        endpoint.setRelayServer(rendezvous);
        endpoint.setLogListener(log);
        String tokenHex = Codec.hex(token);
        String csv = Codec.formatCandidates(Codec.localCandidates(endpoint.localPort()));
        long guestMemberId = ControlClient.join(rendezvous, room, tokenHex, csv);

        ServerSocket localServer = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        TunnelGuest guest = new TunnelGuest(endpoint, rendezvous, room, tokenHex, forceRelay, log, guestMemberId, localServer);
        endpoint.setPeerMessageListener(guest::onPeerMessage);
        endpoint.start();
        guest.bindThread = Thread.startVirtualThread(guest::bindLoop);

        // Wait until the rendezvous server introduced us to the host.
        try {
            if (!guest.hostLatch.await(10, TimeUnit.SECONDS) || guest.hostInfo == null) {
                guest.close();
                throw new IOException("room not found or host not responding");
            }
        } catch (InterruptedException e) {
            guest.close();
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        }

        guest.acceptThread = Thread.startVirtualThread(guest::acceptLoop);
        log.accept("[P2P] joined room " + Codec.formatRoomCode(room) + " - local proxy on 127.0.0.1:" + localServer.getLocalPort());
        return guest;
    }

    private void bindLoop() {
        String bindLine = "BIND G " + room + " " + tokenHex + " " + guestMemberId;
        while (running) {
            endpoint.sendText(bindLine, rendezvous);
            try {
                Thread.sleep(400);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void onPeerMessage(String line) {
        // PEER <memberId> <reflexAddr> <csv>
        String[] p = line.split(" ", 4);
        if (p.length < 4) return;
        try {
            long memberId = Long.parseLong(p[1]);
            InetSocketAddress reflexive = Codec.parseAddress(p[2]);
            List<InetSocketAddress> candidates = new ArrayList<>();
            if (reflexive != null) candidates.add(reflexive);
            for (InetSocketAddress c : Codec.parseCandidates(p[3])) {
                if (!candidates.contains(c)) candidates.add(c);
            }
            HostInfo info = new HostInfo(memberId, reflexive, List.copyOf(candidates));
            if (hostInfo == null || hostInfo.memberId() != memberId) {
                hostInfo = info;
                hostLatch.countDown();
            }
        } catch (RuntimeException e) {
            log.accept("[P2P] bad PEER message: " + line);
        }
    }

    /** The loopback port Minecraft should connect to. */
    public int localPort() {
        return localServer.getLocalPort();
    }

    public HostInfo hostInfo() {
        return hostInfo;
    }

    public long guestMemberId() {
        return guestMemberId;
    }

    /** Whether the most recent tunnel connection used the relay (true) or direct UDP (false). */
    public boolean lastConnectionWasRelay() {
        return lastConnectionWasRelay == 1;
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket socket = localServer.accept();
                Thread.startVirtualThread(() -> handleLocal(socket));
            } catch (IOException e) {
                if (running) log.accept("[P2P] proxy accept failed: " + e.getMessage());
            }
        }
    }

    private void handleLocal(Socket socket) {
        Connection conn = dial();
        if (conn == null) {
            log.accept("[P2P] could not reach host (direct and relay failed)");
            try {
                socket.close();
            } catch (IOException ignored) {
            }
            return;
        }
        StreamPump.bridge(socket, conn);
    }

    private Connection dial() {
        HostInfo info = hostInfo;
        if (info == null) return null;

        if (!forceRelay) {
            long connId = Codec.randomLong();
            Connection conn = endpoint.openInitiatorDirect(connId);
            long deadline = System.currentTimeMillis() + 4000;
            long lastProbe = 0;
            while (System.currentTimeMillis() < deadline && !conn.isOpen() && !conn.isDead()) {
                long now = System.currentTimeMillis();
                if (now - lastProbe >= 200) {
                    lastProbe = now;
                    for (InetSocketAddress candidate : info.candidates()) {
                        endpoint.sendHelloProbe(conn, candidate);
                    }
                }
                try {
                    Thread.sleep(15);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (conn.isOpen()) {
                lastConnectionWasRelay = 0;
                log.accept("[P2P] direct connection established to " + conn.directRemote());
                return conn;
            }
            endpoint.closeConnection(conn, false);
            log.accept("[P2P] direct hole punching failed, falling back to relay");
        }

        long connId = Codec.randomLong();
        Connection conn = endpoint.openInitiatorRelay(connId, info.memberId());
        long deadline = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < deadline && !conn.isOpen() && !conn.isDead()) {
            try {
                Thread.sleep(15);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (conn.isOpen()) {
            lastConnectionWasRelay = 1;
            log.accept("[P2P] connected through relay");
            return conn;
        }
        endpoint.closeConnection(conn, false);
        return null;
    }

    @Override
    public void close() {
        if (!running) return;
        running = false;
        if (bindThread != null) bindThread.interrupt();
        if (acceptThread != null) acceptThread.interrupt();
        try {
            localServer.close();
        } catch (IOException ignored) {
        }
        endpoint.close();
    }
}
