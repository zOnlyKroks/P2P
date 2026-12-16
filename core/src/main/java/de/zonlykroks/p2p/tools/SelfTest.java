package de.zonlykroks.p2p.tools;

import de.zonlykroks.p2p.Codec;
import de.zonlykroks.p2p.guest.TunnelGuest;
import de.zonlykroks.p2p.host.TunnelHost;
import de.zonlykroks.p2p.server.RendezvousServer;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * End-to-end self test requiring no test framework: starts the rendezvous server, a TCP echo server
 * pretending to be the LAN Minecraft server, a tunnel host and tunnel guests, then echoes data over
 * both the direct UDP path and the forced relay path.
 */
public final class SelfTest {

    public static void main(String[] args) throws Exception {
        int port = freePort();
        RendezvousServer server = new RendezvousServer(port);
        server.start();
        System.out.println("[selftest] rendezvous on port " + port);

        ServerSocket echo = startEchoServer();
        int echoPort = echo.getLocalPort();
        System.out.println("[selftest] fake LAN server on 127.0.0.1:" + echoPort);

        try {
            // ---------- direct path ----------
            {
                String room = Codec.newRoomCode();
                byte[] token = Codec.newToken();
                InetSocketAddress rendezvous = new InetSocketAddress(InetAddress.getLoopbackAddress(), port);
                TunnelHost host = TunnelHost.start(room, token, rendezvous, echoPort, s -> System.out.println("  host " + s));
                TunnelGuest guest = null;
                try {
                    guest = TunnelGuest.connect(room, token, rendezvous, false, s -> System.out.println("  guest " + s));
                    testEcho(guest.localPort(), 512 * 1024);
                    if (guest.lastConnectionWasRelay()) throw new AssertionError("expected direct path on loopback");
                    System.out.println("[selftest] direct path OK (512 KiB echo)");

                    // multiple concurrent connections through the same guest proxy
                    testConcurrent(guest.localPort(), 4, 64 * 1024);
                    System.out.println("[selftest] direct path concurrent connections OK");
                } finally {
                    if (guest != null) guest.close();
                    host.close();
                }
            }

            // ---------- relay path ----------
            {
                String room = Codec.newRoomCode();
                byte[] token = Codec.newToken();
                InetSocketAddress rendezvous = new InetSocketAddress(InetAddress.getLoopbackAddress(), port);
                TunnelHost host = TunnelHost.start(room, token, rendezvous, echoPort, s -> System.out.println("  host " + s));
                TunnelGuest guest = null;
                try {
                    guest = TunnelGuest.connect(room, token, rendezvous, true, s -> System.out.println("  guest " + s));
                    testEcho(guest.localPort(), 256 * 1024);
                    if (!guest.lastConnectionWasRelay()) throw new AssertionError("expected relay path when forced");
                    System.out.println("[selftest] relay path OK (256 KiB echo)");
                } finally {
                    if (guest != null) guest.close();
                    host.close();
                }
            }

            System.out.println("[selftest] ALL TESTS PASSED");
        } finally {
            server.close();
            echo.close();
        }
    }

    private static void testEcho(int localPort, int size) throws Exception {
        byte[] data = new byte[size];
        new Random(1234).nextBytes(data);
        byte[] expected = sha256(data);

        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), localPort)) {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(30_000);
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            out.writeInt(size);
            out.write(data);
            out.flush();
            socket.shutdownOutput();

            DataInputStream in = new DataInputStream(socket.getInputStream());
            int echoedSize = in.readInt();
            if (echoedSize != size) throw new AssertionError("echo size mismatch: " + echoedSize);
            byte[] echoed = in.readNBytes(size);
            int extra = in.read();
            if (extra != -1) throw new AssertionError("unexpected trailing byte");
            if (!MessageDigest.isEqual(sha256(echoed), expected)) throw new AssertionError("echo payload mismatch");
        }
    }

    private static void testConcurrent(int localPort, int count, int size) throws Exception {
        List<Thread> threads = new ArrayList<>();
        List<Throwable> errors = java.util.Collections.synchronizedList(new ArrayList<>());
        for (int i = 0; i < count; i++) {
            Thread t = new Thread(() -> {
                try {
                    testEcho(localPort, size);
                } catch (Throwable e) {
                    errors.add(e);
                }
            }, "selftest-client-" + i);
            threads.add(t);
            t.start();
        }
        for (Thread t : threads) t.join();
        if (!errors.isEmpty()) throw new AssertionError("concurrent echo failed", errors.get(0));
    }

    private static ServerSocket startEchoServer() throws IOException {
        ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread thread = new Thread(() -> {
            while (!server.isClosed()) {
                try {
                    Socket socket = server.accept();
                    Thread.startVirtualThread(() -> echo(socket));
                } catch (IOException e) {
                    return;
                }
            }
        }, "selftest-echo-accept");
        thread.setDaemon(true);
        thread.start();
        return server;
    }

    private static void echo(Socket socket) {
        try (socket) {
            DataInputStream in = new DataInputStream(socket.getInputStream());
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            int size = in.readInt();
            out.writeInt(size);
            out.flush();
            byte[] buf = new byte[8192];
            int remaining = size;
            while (remaining > 0) {
                int n = in.read(buf, 0, Math.min(buf.length, remaining));
                if (n < 0) throw new EOFException();
                out.write(buf, 0, n);
                remaining -= n;
            }
            out.flush();
            socket.shutdownOutput();
        } catch (IOException ignored) {
        }
    }

    private static byte[] sha256(byte[] data) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(data);
    }

    private static int freePort() throws IOException {
        try (java.net.DatagramSocket socket = new java.net.DatagramSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        }
    }
}
