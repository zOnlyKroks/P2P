package de.zonlykroks.p2p.host;

import de.zonlykroks.p2p.Codec;
import de.zonlykroks.p2p.nat.NatDiscovery;
import de.zonlykroks.p2p.nat.PortMapping;
import de.zonlykroks.p2p.transport.Connection;
import de.zonlykroks.p2p.transport.StreamPump;
import de.zonlykroks.p2p.transport.TunnelEndpoint;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Host side of the serverless hole-punching tunnel.
 *
 * <p>Workflow: the host produces an offer code (its candidate endpoints). A guest answers with a reply
 * code containing the guest's candidates. Both sides then continuously send hole-punching UDP probes to
 * each other's candidates from their tunnel sockets until the NAT mappings cross and the guest's HELLO
 * reaches the host. No signaling server or relay is involved; {@link #discoverPublicAddress} can optionally add
 * a public candidate via a router port forward (PCP / NAT-PMP / UPnP) or a STUN lookup.</p>
 */
public final class TunnelHost implements AutoCloseable {

    private final TunnelEndpoint endpoint;
    private final String room;
    private final byte[] token;
    private final int lanPort;
    private final List<InetSocketAddress> candidates;
    private final Map<Long, Guest> guests = new LinkedHashMap<>(); // guarded by itself, insertion order = friend numbering
    private final Consumer<String> log;
    private volatile boolean running = true;
    private Thread punchThread;
    private PortMapping portMapping; // guarded by candidates
    private volatile NatDiscovery.Result publicAddress;

    private static final class Guest {
        final long id;
        final List<InetSocketAddress> candidates;
        volatile InetSocketAddress remote;

        Guest(long id, List<InetSocketAddress> candidates) {
            this.id = id;
            this.candidates = candidates;
        }
    }

    /** Immutable snapshot of a friend attached to the host, for UI display. */
    public record GuestInfo(long id, int index, boolean connected, InetSocketAddress remote, int connections) {
    }

    private TunnelHost(TunnelEndpoint endpoint, String room, byte[] token, int lanPort,
                       List<InetSocketAddress> candidates, Consumer<String> log) {
        this.endpoint = endpoint;
        this.room = room;
        this.token = token;
        this.lanPort = lanPort;
        this.candidates = candidates;
        this.log = log;
    }

    /**
     * Starts hosting on a fresh UDP socket. {@code publicIp} is optional: if the router preserves source
     * ports, advertising {@code publicIp:localPort} lets remote guests punch through a predictable NAT.
     */
    public static TunnelHost start(String room, byte[] token, int lanPort, InetAddress publicIp, Consumer<String> log) throws IOException {
        TunnelEndpoint endpoint = new TunnelEndpoint(token);
        endpoint.setLogListener(log);
        List<InetSocketAddress> candidates = new ArrayList<>(Codec.localCandidates(endpoint.localPort()));
        if (publicIp != null) {
            Codec.addCandidate(candidates, new InetSocketAddress(publicIp, endpoint.localPort()));
        }
        TunnelHost host = new TunnelHost(endpoint, room, token, lanPort, candidates, log);
        endpoint.setConnectionListener(host::onConnection);
        endpoint.start();
        host.punchThread = Thread.startVirtualThread(host::punchLoop);
        log.accept("[P2P] hosting room " + Codec.formatRoomCode(room) + " on LAN port " + lanPort
                + " (UDP " + endpoint.localPort() + ")");
        log.accept("[P2P] offer candidates: " + Codec.formatCandidates(candidates));
        return host;
    }

    /** Copy-paste code handed to the guest: contains our candidates and the room token. */
    public String offerCode() {
        synchronized (candidates) {
            return Codec.buildCode('A', room, token, List.copyOf(candidates));
        }
    }

    /**
     * Looks for a public address for our tunnel socket in the background (see {@link NatDiscovery}). A found
     * address becomes the first offer candidate, so call {@link #offerCode()} again afterwards. Any router port
     * forward is owned by this host and removed on {@link #close()}.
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
            if (result.found()) log.accept("[P2P] offer candidates: " + Codec.formatCandidates(candidates()));
            if (onDone != null) onDone.accept(result);
        });
    }

    /** Result of {@link #discoverPublicAddress}, or null while it is still running / was never started. */
    public NatDiscovery.Result publicAddress() {
        return publicAddress;
    }

    /**
     * Accepts a guest's reply code and starts punching toward the guest's candidates.
     *
     * @return null on success, or a human-readable error message
     */
    public String addGuestReply(String rawReplyCode) {
        Codec.PeerCode code = Codec.parseCode(rawReplyCode);
        if (code == null || code.role() != 'B') return "Invalid reply code.";
        if (!code.room().equalsIgnoreCase(room)) return "That reply code is for a different room.";
        if (!MessageDigest.isEqual(code.token(), token)) return "That reply code belongs to a different host session.";
        if (code.peerId() == 0) return "That reply code is missing a guest id.";
        if (code.candidates().isEmpty()) return "That reply code contains no addresses.";
        synchronized (guests) {
            if (guests.containsKey(code.peerId())) return "That reply code was already added.";
            guests.put(code.peerId(), new Guest(code.peerId(), List.copyOf(code.candidates())));
        }
        log.accept("[P2P] friend reply accepted, punching toward " + Codec.formatCandidates(code.candidates()));
        return null;
    }

    /** Snapshot of attached friends in the order they were added, with live tunnel connectivity. */
    public List<GuestInfo> guests() {
        synchronized (guests) {
            List<GuestInfo> out = new ArrayList<>(guests.size());
            int index = 1;
            for (Guest g : guests.values()) {
                int open = endpoint.openConnectionCount(g.id);
                out.add(new GuestInfo(g.id, index++, open > 0, g.remote, open));
            }
            return out;
        }
    }

    /** Removes a friend and aborts all of their active tunnel connections. */
    public boolean removeGuest(long guestId) {
        Guest removed;
        synchronized (guests) {
            removed = guests.remove(guestId);
        }
        if (removed == null) return false;
        endpoint.closeConnectionsForGuest(guestId);
        log.accept("[P2P] removed friend (guest id " + Long.toHexString(guestId) + ")");
        return true;
    }

    private void punchLoop() {
        while (running) {
            List<List<InetSocketAddress>> snapshot;
            synchronized (guests) {
                snapshot = new ArrayList<>(guests.size());
                for (Guest g : guests.values()) snapshot.add(g.candidates);
            }
            for (List<InetSocketAddress> guest : snapshot) {
                for (InetSocketAddress candidate : guest) {
                    endpoint.sendPunch(candidate);
                }
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void onConnection(Connection conn) {
        Guest guest;
        synchronized (guests) {
            guest = guests.get(conn.guestId());
            if (guest != null) {
                guest.remote = conn.directRemote();
            }
        }
        if (guest == null) {
            // Unknown, removed, or kicked guest: do not forward anything to the LAN server.
            log.accept("[P2P] rejected connection from unknown guest id " + Long.toHexString(conn.guestId()));
            conn.closeNow();
            return;
        }
        Thread.startVirtualThread(() -> forward(conn));
    }

    private void forward(Connection conn) {
        try {
            Socket socket = new Socket();
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), lanPort), 5000);
            log.accept("[P2P] guest hole-punched through: " + (conn.directRemote() != null ? Codec.formatAddress(conn.directRemote()) : "?"));
            StreamPump.bridge(socket, conn);
        } catch (IOException e) {
            log.accept("[P2P] could not forward guest to LAN server: " + e.getMessage());
            conn.closeNow();
        }
    }

    public String room() {
        return room;
    }

    public List<InetSocketAddress> candidates() {
        synchronized (candidates) {
            return List.copyOf(candidates);
        }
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
        endpoint.close();
        log.accept("[P2P] stopped hosting room " + Codec.formatRoomCode(room));
    }
}
