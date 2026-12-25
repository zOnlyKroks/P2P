package de.zonlykroks.p2p.tools;

import de.zonlykroks.p2p.Codec;
import de.zonlykroks.p2p.guest.TunnelGuest;
import de.zonlykroks.p2p.host.TunnelHost;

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
import java.util.concurrent.atomic.AtomicBoolean;

public final class SelfTest {

    static void main(String[] args) throws Exception {
        testCodecRoundTrip();
        testRedaction();

        ServerSocket echo = startEchoServer();
        int echoPort = echo.getLocalPort();
        System.out.println("[selftest] fake LAN server on 127.0.0.1:" + echoPort);

        try {
            String room = Codec.newRoomCode();
            byte[] token = Codec.newToken();
            TunnelHost host = TunnelHost.start(room, token, echoPort, null, s -> System.out.println("  host " + s));
            TunnelGuest guest = null;
            TunnelGuest guest2 = null;
            TunnelGuest guest3 = null;
            try {
                String offerCode = host.offerCode();
                Codec.PeerCode offer = Codec.parseCode(offerCode);
                if (offer == null || offer.role() != 'A' || !offer.room().equals(room) || !MessageDigest.isEqual(offer.token(), token)) {
                    throw new AssertionError("offer code roundtrip failed");
                }
                System.out.println("[selftest] offer code length: " + offerCode.length());

                guest = TunnelGuest.prepare(offer.room(), offer.token(), offer.candidates(), null, "Alice", s -> System.out.println("  guest " + s));
                String replyCode = guest.replyCode();
                Codec.PeerCode reply = Codec.parseCode(replyCode);
                if (reply == null || reply.role() != 'B' || !reply.room().equals(room) || !MessageDigest.isEqual(reply.token(), token)) {
                    throw new AssertionError("reply code roundtrip failed");
                }
                System.out.println("[selftest] reply code length: " + replyCode.length());

                if (host.addGuestReply("P2PB-garbage") == null) throw new AssertionError("malformed reply accepted");
                if (host.addGuestReply(reserveReply(room, token)) == null) {
                    throw new AssertionError("reply for a different session token was accepted");
                }
                TunnelHost.ReplyError error = host.addGuestReply(replyCode);
                if (error != null) throw new AssertionError("valid reply rejected: " + error);

                AtomicBoolean hostReady = new AtomicBoolean();
                guest.setOnHostReady(() -> hostReady.set(true));

                testEcho(guest.localPort(), 512 * 1024);
                System.out.println("[selftest] hole-punched direct path OK (512 KiB echo)");

                long readyDeadline = System.currentTimeMillis() + 3000;
                while (!hostReady.get() && System.currentTimeMillis() < readyDeadline) {
                    Thread.sleep(20);
                }
                if (!hostReady.get()) throw new AssertionError("onHostReady callback never fired");
                System.out.println("[selftest] host punch detection OK");

                testConcurrent(guest.localPort(), 4, 64 * 1024);
                System.out.println("[selftest] concurrent connections OK");

                // Multiple friends: every guest gets its own reply code; the host accepts them all.
                guest2 = TunnelGuest.prepare(offer.room(), offer.token(), offer.candidates(), null, "Bob_2", s -> System.out.println("  guest2 " + s));
                guest3 = TunnelGuest.prepare(offer.room(), offer.token(), offer.candidates(), null, "", s -> System.out.println("  guest3 " + s));
                TunnelHost.ReplyError err2 = host.addGuestReply(guest2.replyCode());
                TunnelHost.ReplyError err3 = host.addGuestReply(guest3.replyCode());
                if (err2 != null) throw new AssertionError("guest2 reply rejected: " + err2);
                if (err3 != null) throw new AssertionError("guest3 reply rejected: " + err3);

                // Live online state: hold one open tunnel connection for guest2 and verify the host reports it.
                Socket held = new Socket(InetAddress.getLoopbackAddress(), guest2.localPort());
                try {
                    held.setSoTimeout(5000);
                    long deadline = System.currentTimeMillis() + 5000;
                    boolean seen = false;
                    while (System.currentTimeMillis() < deadline && !seen) {
                        for (TunnelHost.GuestInfo info : host.guests()) {
                            if (info.id() == guest2.guestId() && info.connected() && info.connections() >= 1) seen = true;
                        }
                        if (!seen) Thread.sleep(20);
                    }
                    if (!seen) throw new AssertionError("host did not report live connected state for guest2");
                    System.out.println("[selftest] live online/tunnel state OK");
                } finally {
                    held.close();
                }

                int[] ports = {guest.localPort(), guest2.localPort(), guest3.localPort()};
                int[] sizes = {128 * 1024, 256 * 1024, 96 * 1024};
                List<Thread> guests = new ArrayList<>();
                List<Throwable> guestErrors = java.util.Collections.synchronizedList(new ArrayList<>());
                for (int i = 0; i < ports.length; i++) {
                    final int port = ports[i];
                    final int size = sizes[i];
                    Thread t = new Thread(() -> {
                        try {
                            testEcho(port, size);
                        } catch (Throwable e) {
                            guestErrors.add(e);
                        }
                    }, "selftest-guest-" + i);
                    guests.add(t);
                    t.start();
                }
                for (Thread t : guests) t.join();
                if (!guestErrors.isEmpty()) throw new AssertionError("multi-guest echo failed", guestErrors.get(0));
                System.out.println("[selftest] 3 friends echoing concurrently OK");

                // Host-side friend tracking: all three are visible with sequential friend numbers.
                List<TunnelHost.GuestInfo> infos = host.guests();
                if (infos.size() != 3) throw new AssertionError("expected 3 tracked guests, got " + infos.size());
                for (int i = 0; i < infos.size(); i++) {
                    if (infos.get(i).index() != i + 1) throw new AssertionError("unexpected friend index ordering");
                }
                List<String> names = infos.stream().map(TunnelHost.GuestInfo::name).toList();
                if (!names.equals(List.of("Alice", "Bob_2", ""))) throw new AssertionError("unexpected friend names: " + names);
                // Removing a friend drops them from the list and aborts their tunnel connections.
                guest2.setOnHostReady(null);
                if (!host.removeGuest(guest2.guestId())) throw new AssertionError("removeGuest returned false");
                List<TunnelHost.GuestInfo> afterRemove = host.guests();
                if (afterRemove.size() != 2) throw new AssertionError("expected 2 guests after removal, got " + afterRemove.size());
                for (TunnelHost.GuestInfo info : afterRemove) {
                    if (info.id() == guest2.guestId()) throw new AssertionError("removed guest still listed");
                }
                try {
                    testEcho(guest2.localPort(), 4096);
                    throw new AssertionError("removed guest could still echo data");
                } catch (IOException expected) {
                    // expected: the removed guest's tunnel connection is reset / cannot punch back in
                }
                System.out.println("[selftest] host friend tracking + removal OK");
            } finally {
                if (guest3 != null) guest3.close();
                if (guest2 != null) guest2.close();
                if (guest != null) guest.close();
                host.close();
            }
            System.out.println("[selftest] ALL TESTS PASSED");
        } finally {
            echo.close();
        }
    }

    private static String reserveReply(String room, byte[] otherToken) {
        byte[] wrongToken = otherToken.clone();
        wrongToken[0] ^= 0x55;
        return Codec.buildCode('B', room, wrongToken, List.of(new InetSocketAddress(InetAddress.getLoopbackAddress(), 12345)));
    }

    private static void testCodecRoundTrip() {
        String room = Codec.newRoomCode();
        byte[] token = Codec.newToken();
        List<InetSocketAddress> candidates = List.of(
                new InetSocketAddress("192.168.1.50", 41234),
                new InetSocketAddress("203.0.113.7", 41234),
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 41234));
        long peerId = 0x1234abcdL;
        for (char role : new char[]{'A', 'B'}) {
            long expectedPeerId = role == 'B' ? peerId : 0L;
            String code = Codec.buildCode(role, room, token, candidates, expectedPeerId, "Steve");
            Codec.PeerCode parsed = Codec.parseCode(code);
            if (parsed == null) throw new AssertionError("code parse failed: " + code);
            if (parsed.role() != role) throw new AssertionError("role mismatch");
            if (!parsed.name().equals("Steve")) throw new AssertionError("name mismatch: " + parsed.name());
            if (parsed.peerId() != expectedPeerId) throw new AssertionError("peer id mismatch");
            if (!parsed.room().equals(room)) throw new AssertionError("room mismatch");
            if (!MessageDigest.isEqual(parsed.token(), token)) throw new AssertionError("token mismatch");
            if (parsed.candidates().size() != candidates.size()) throw new AssertionError("candidate count mismatch");
            for (int i = 0; i < candidates.size(); i++) {
                if (!parsed.candidates().get(i).equals(candidates.get(i))) {
                    throw new AssertionError("candidate mismatch at " + i);
                }
            }
        }

        String hostile = Codec.buildCode('B', room, token, candidates, peerId, "\u00a7cEvil|1.2.3.4:5\n name_too_long");
        String cleaned = Codec.parseCode(hostile).name();
        if (!cleaned.equals("cEvil12345name_t")) throw new AssertionError("name not cleaned: " + cleaned);

        String unnamed = Codec.buildCode('B', room, token, candidates, peerId, null);
        if (!Codec.parseCode(unnamed).name().isEmpty()) throw new AssertionError("expected empty name");
        System.out.println("[selftest] offer/reply code encoding OK");
    }

    private static void testRedaction() throws IOException {
        for (String hidden : new String[]{"8.8.8.8", "100.64.1.2", "2001:db8::1", "fd00::1"}) {
            String out = Codec.redact(new InetSocketAddress(InetAddress.getByName(hidden), 4000));
            if (!out.matches("<IPv[46]>:4000")) throw new AssertionError(hidden + " logged as " + out);
        }
        String lan = Codec.redact(new InetSocketAddress("192.168.1.50", 4000));
        if (!lan.equals("192.168.1.50:4000")) throw new AssertionError("LAN address logged as " + lan);
        System.out.println("[selftest] log redaction OK");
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
}
