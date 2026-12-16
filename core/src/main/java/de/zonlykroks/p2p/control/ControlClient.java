package de.zonlykroks.p2p.control;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * Tiny line-based TCP control client for the rendezvous server (CREATE / JOIN / DELETE).
 */
public final class ControlClient {

    private ControlClient() {
    }

    public static long create(InetSocketAddress rendezvous, String room, String tokenHex, String candidatesCsv) throws IOException {
        String response = sendLine(rendezvous, "CREATE " + room + " " + tokenHex + " " + safe(candidatesCsv));
        return parseOkMember(response);
    }

    public static long join(InetSocketAddress rendezvous, String room, String tokenHex, String candidatesCsv) throws IOException {
        String response = sendLine(rendezvous, "JOIN " + room + " " + tokenHex + " " + safe(candidatesCsv));
        return parseOkMember(response);
    }

    public static void delete(InetSocketAddress rendezvous, String room, String tokenHex) throws IOException {
        String response = sendLine(rendezvous, "DELETE " + room + " " + tokenHex);
        if (!response.startsWith("OK")) throw new IOException("rendezvous refused: " + response);
    }

    private static String safe(String csv) {
        if (csv == null || csv.isBlank()) return "-";
        return csv.replace(' ', '_');
    }

    private static long parseOkMember(String response) throws IOException {
        if (response.startsWith("OK ")) {
            try {
                return Long.parseLong(response.substring(3).trim());
            } catch (NumberFormatException e) {
                throw new IOException("malformed rendezvous response: " + response);
            }
        }
        throw new IOException("rendezvous refused: " + response);
    }

    private static String sendLine(InetSocketAddress address, String line) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(address, 5000);
            socket.setSoTimeout(5000);
            BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
            writer.write(line);
            writer.write('\n');
            writer.flush();
            BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            String response = reader.readLine();
            if (response == null) throw new IOException("rendezvous closed the connection");
            return response.trim();
        }
    }
}
