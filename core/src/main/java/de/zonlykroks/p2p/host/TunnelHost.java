package de.zonlykroks.p2p.host;

import de.zonlykroks.p2p.Codec;
import de.zonlykroks.p2p.control.ControlClient;
import de.zonlykroks.p2p.transport.Connection;
import de.zonlykroks.p2p.transport.StreamPump;
import de.zonlykroks.p2p.transport.TunnelEndpoint;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.List;
import java.util.function.Consumer;

/**
 * Host side of the tunnel: registers a room with the rendezvous server, answers peer HELLOs and
 * forwards every accepted tunnel connection to the local "Open to LAN" TCP port.
 */
public final class TunnelHost implements AutoCloseable {

    private final TunnelEndpoint endpoint;
    private final InetSocketAddress rendezvous;
    private final String room;
    private final byte[] token;
    private final String tokenHex;
    private final int lanPort;
    private final long memberId;
    private final List<InetSocketAddress> candidates;
    private final Consumer<String> log;
    private volatile boolean running = true;
    private Thread bindThread;

    private TunnelHost(TunnelEndpoint endpoint, InetSocketAddress rendezvous, String room, byte[] token, String tokenHex,
                       int lanPort, long memberId, List<InetSocketAddress> candidates, Consumer<String> log) {
        this.endpoint = endpoint;
        this.rendezvous = rendezvous;
        this.room = room;
        this.token = token;
        this.tokenHex = tokenHex;
        this.lanPort = lanPort;
        this.memberId = memberId;
        this.candidates = candidates;
        this.log = log;
    }

    public static TunnelHost start(String room, byte[] token, InetSocketAddress rendezvous, int lanPort, Consumer<String> log) throws IOException {
        TunnelEndpoint endpoint = new TunnelEndpoint(token, room);
        endpoint.setRelayServer(rendezvous);
        endpoint.setLogListener(log);
        List<InetSocketAddress> candidates = Codec.localCandidates(endpoint.localPort());
        String csv = Codec.formatCandidates(candidates);
        String tokenHex = Codec.hex(token);
        long memberId = ControlClient.create(rendezvous, room, tokenHex, csv);

        TunnelHost host = new TunnelHost(endpoint, rendezvous, room, token, tokenHex, lanPort, memberId, candidates, log);
        endpoint.setConnectionListener(host::onConnection);
        endpoint.start();
        host.bindThread = Thread.startVirtualThread(host::bindLoop);
        log.accept("[P2P] hosting room " + Codec.formatRoomCode(room) + " on LAN port " + lanPort + " (UDP " + endpoint.localPort() + ")");
        return host;
    }

    private void bindLoop() {
        String bindLine = "BIND H " + room + " " + tokenHex + " " + memberId;
        while (running) {
            endpoint.sendText(bindLine, rendezvous);
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void onConnection(Connection conn) {
        Thread.startVirtualThread(() -> forward(conn));
    }

    private void forward(Connection conn) {
        try {
            Socket socket = new Socket();
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), lanPort), 5000);
            log.accept("[P2P] guest connected via " + (conn.isRelay() ? "relay" : "direct " + conn.directRemote()));
            StreamPump.bridge(socket, conn);
        } catch (IOException e) {
            log.accept("[P2P] could not forward guest to LAN server: " + e.getMessage());
            conn.closeNow();
        }
    }

    public String room() {
        return room;
    }

    public long memberId() {
        return memberId;
    }

    public int udpPort() {
        return endpoint.localPort();
    }

    public List<InetSocketAddress> candidates() {
        return candidates;
    }

    public InetSocketAddress rendezvous() {
        return rendezvous;
    }

    @Override
    public void close() {
        if (!running) return;
        running = false;
        if (bindThread != null) bindThread.interrupt();
        endpoint.close();
        try {
            ControlClient.delete(rendezvous, room, tokenHex);
        } catch (IOException ignored) {
        }
        log.accept("[P2P] stopped hosting room " + Codec.formatRoomCode(room));
    }
}
