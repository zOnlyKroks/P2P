package de.zonlykroks.p2p.transport;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;

/**
 * Bridges a TCP socket and a reliable tunnel {@link Connection} by pumping bytes in both directions.
 */
public final class StreamPump {

    private StreamPump() {
    }

    public static void bridge(Socket tcp, Connection conn) {
        Thread upload = Thread.startVirtualThread(() -> pumpTcpToTunnel(tcp, conn));
        Thread download = Thread.startVirtualThread(() -> pumpTunnelToTcp(tcp, conn));
        try {
            upload.join();
            download.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try {
            tcp.close();
        } catch (IOException ignored) {
        }
        conn.retire();
    }

    private static void pumpTcpToTunnel(Socket tcp, Connection conn) {
        try {
            InputStream in = tcp.getInputStream();
            OutputStream out = conn.getOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0) {
                out.write(buf, 0, n);
            }
            out.close(); // sends a reliable FIN once all buffered bytes are delivered
        } catch (IOException e) {
            conn.closeNow();
        }
    }

    private static void pumpTunnelToTcp(Socket tcp, Connection conn) {
        try {
            InputStream in = conn.getInputStream();
            OutputStream out = tcp.getOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0) {
                out.write(buf, 0, n);
            }
            out.flush();
            try {
                tcp.shutdownOutput();
            } catch (IOException ignored) {
            }
        } catch (IOException e) {
            conn.closeNow();
        }
    }
}
