package de.zonlykroks.p2p.guest;

import de.zonlykroks.p2p.Codec;
import de.zonlykroks.p2p.nat.NatDiscovery;
import de.zonlykroks.p2p.nat.PortMapping;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Punches toward the host and exposes a loopback TCP proxy for Minecraft to connect to. */
public final class TunnelGuest implements AutoCloseable {

    private final TunnelEndpoint endpoint;
    private final String room;
    private final byte[] token;
    private final List<InetSocketAddress> hostCandidates;
    private final List<InetSocketAddress> candidates;
    private final ServerSocket localServer;
    private final long guestId;
    private final String name;
    private final Consumer<String> log;
    private volatile boolean running = true;
    private volatile boolean hostPunched;
    private volatile InetSocketAddress punchedFrom;
    private volatile Runnable onHostReady;
    private volatile Consumer<InetSocketAddress> onConnected;
    private volatile Runnable onConnectionFailed;
    private volatile Runnable onDisconnected;
    private final AtomicInteger openConnections = new AtomicInteger();
    private Thread punchThread;
    private Thread acceptThread;
    private PortMapping portMapping; // guarded by candidates
    private volatile NatDiscovery.Result publicAddress;

    private TunnelGuest(TunnelEndpoint endpoint, String room, byte[] token, List<InetSocketAddress> hostCandidates,
                        List<InetSocketAddress> candidates, ServerSocket localServer, long guestId, String name, Consumer<String> log) {
        this.endpoint = endpoint;
        this.room = room;
        this.token = token;
        this.hostCandidates = hostCandidates;
        this.candidates = candidates;
        this.localServer = localServer;
        this.guestId = guestId;
        this.name = name;
        this.log = log;
    }

    public long guestId() {
        return guestId;
    }

    /**
     * Prepares a guest session from a parsed host offer. {@code publicIp} is optional and mirrors the host
     * side (advertised as {@code publicIp:localPort} for port-preserving NATs). {@code name} is shown to the host.
     */
    public static TunnelGuest prepare(String room, byte[] token, List<InetSocketAddress> hostCandidates,
                                      InetAddress publicIp, String name, Consumer<String> log) throws IOException {
        if (hostCandidates == null || hostCandidates.isEmpty()) {
            throw new IOException("offer contains no host addresses");
        }
        TunnelEndpoint endpoint = new TunnelEndpoint(token);
        endpoint.setLogListener(log);
        List<InetSocketAddress> candidates = new ArrayList<>(Codec.localCandidates(endpoint.localPort()));
        if (publicIp != null) {
            Codec.addCandidate(candidates, new InetSocketAddress(publicIp, endpoint.localPort()));
        }
        ServerSocket localServer = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        long guestId = Codec.randomLong();
        if (guestId == 0) guestId = 1;
        TunnelGuest guest = new TunnelGuest(endpoint, room, token, List.copyOf(hostCandidates), candidates, localServer, guestId, name, log);
        endpoint.setPunchListener(guest::onPunchFromHost);
        endpoint.start();
        guest.acceptThread = Thread.startVirtualThread(guest::acceptLoop);
        guest.punchThread = Thread.startVirtualThread(guest::punchLoop);
        log.accept("[P2P] prepared reply for room " + Codec.formatRoomCode(room) + " - local proxy on 127.0.0.1:" + localServer.getLocalPort());
        log.accept("[P2P] reply candidates: " + Codec.redact(candidates));
        return guest;
    }

    public String replyCode() {
        synchronized (candidates) {
            return Codec.buildCode('B', room, token, List.copyOf(candidates), guestId, name);
        }
    }

    /**
     * Looks for a public address for our tunnel socket in the background (see {@link NatDiscovery}). A found
     * address becomes the first reply candidate. Any router port forward is removed on {@link #close()}.
     */
    public void discoverPublicAddress(NatDiscovery.Options options, Consumer<NatDiscovery.Result> onDone) {
        Thread.startVirtualThread(() -> {
            NatDiscovery.Result result = NatDiscovery.discover(endpoint, options, log);
            synchronized (candidates) {
                if (!running) {
                    if (result.mapping() != null) result.mapping().close();
                    return;
                }
                portMapping = result.mapping();
                publicAddress = result;
                if (result.found()) Codec.addCandidate(candidates, result.external());
            }
            if (result.found()) log.accept("[P2P] reply candidates: " + Codec.redact(candidates()));
            if (onDone != null) onDone.accept(result);
        });
    }

    public int localPort() {
        return localServer.getLocalPort();
    }

    public List<InetSocketAddress> candidates() {
        synchronized (candidates) {
            return List.copyOf(candidates);
        }
    }

    /** Called once (on the transport IO thread) when the host's first hole-punching probe reaches us. */
    public void setOnHostReady(Runnable listener) {
        boolean fireNow;
        synchronized (this) {
            this.onHostReady = listener;
            fireNow = hostPunched;
        }
        if (fireNow && listener != null) {
            Thread.startVirtualThread(listener);
        }
    }

    /** Called once the first proxied connection completes the tunnel handshake (the path is actually open). */
    public void setOnConnected(Consumer<InetSocketAddress> listener) {
        this.onConnected = listener;
    }

    /** Called when a proxied connection could not reach the host. */
    public void setOnConnectionFailed(Runnable listener) {
        this.onConnectionFailed = listener;
    }

    /** Called when the last open proxied connection closes again. */
    public void setOnDisconnected(Runnable listener) {
        this.onDisconnected = listener;
    }

    private void onPunchFromHost(InetSocketAddress from) {
        boolean first;
        Runnable callback;
        synchronized (this) {
            first = !hostPunched;
            hostPunched = true;
            if (from != null) punchedFrom = from;
            callback = onHostReady;
        }
        if (first) {
            assert from != null;
            log.accept("[P2P] host started punching (" + Codec.redact(from) + ")");
            if (callback != null) {
                Thread.startVirtualThread(callback);
            }
        }
    }

    private void punchLoop() {
        while (running && !hostPunched) {
            for (InetSocketAddress candidate : hostCandidates) {
                endpoint.sendPunch(candidate);
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                return;
            }
        }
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
            log.accept("[P2P] hole punching failed: could not reach the host");
            Runnable listener = onConnectionFailed;
            if (listener != null) {
                try {
                    listener.run();
                } catch (RuntimeException e) {
                    log.accept("[P2P] connection failure listener failed: " + e);
                }
            }
            try {
                socket.close();
            } catch (IOException ignored) {
            }
            return;
        }
        InetSocketAddress remote = conn.directRemote();
        log.accept("[P2P] hole punched to " + Codec.redact(remote));
        if (openConnections.incrementAndGet() == 1) {
            Consumer<InetSocketAddress> listener = onConnected;
            if (listener != null) {
                try {
                    listener.accept(remote);
                } catch (RuntimeException e) {
                    log.accept("[P2P] connected listener failed: " + e);
                }
            }
        }
        try {
            StreamPump.bridge(socket, conn);
        } finally {
            if (openConnections.decrementAndGet() == 0) {
                Runnable listener = onDisconnected;
                if (listener != null) {
                    try {
                        listener.run();
                    } catch (RuntimeException e) {
                        log.accept("[P2P] disconnected listener failed: " + e);
                    }
                }
            }
        }
    }

    private Connection dial() {
        List<InetSocketAddress> targets = new ArrayList<>(hostCandidates);
        InetSocketAddress punched = punchedFrom;
        if (punched != null) Codec.addCandidate(targets, punched);
        long connId = Codec.randomLong();
        Connection conn = endpoint.openInitiator(connId, guestId);
        long deadline = System.currentTimeMillis() + 10_000;
        long lastProbe = 0;
        while (System.currentTimeMillis() < deadline && !conn.isOpen() && !conn.isDead()) {
            long now = System.currentTimeMillis();
            if (now - lastProbe >= 200) {
                lastProbe = now;
                for (InetSocketAddress candidate : targets) {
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
            return conn;
        }
        endpoint.closeConnection(conn, false);
        return null;
    }

    @Override
    public void close() {
        PortMapping mapping;
        synchronized (candidates) {
            if (!running) return;
            running = false;
            mapping = portMapping;
            portMapping = null;
        }
        if (mapping != null) mapping.close();
        if (punchThread != null) punchThread.interrupt();
        if (acceptThread != null) acceptThread.interrupt();
        try {
            localServer.close();
        } catch (IOException ignored) {
        }
        endpoint.close();
    }
}
