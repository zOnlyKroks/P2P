package de.zonlykroks.p2p.nat;

import de.zonlykroks.p2p.Codec;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Minimal UPnP Internet Gateway Device client: SSDP discovery on the LAN, then SOAP calls to the router's
 * WANIPConnection / WANPPPConnection service for the external IP and a UDP port mapping.
 */
final class UpnpClient {

    private static final InetSocketAddress SSDP = new InetSocketAddress("239.255.255.250", 1900);
    private static final String[] SEARCH_TARGETS = {
            "urn:schemas-upnp-org:device:InternetGatewayDevice:1",
            "urn:schemas-upnp-org:device:InternetGatewayDevice:2",
            "urn:schemas-upnp-org:service:WANIPConnection:1",
            "urn:schemas-upnp-org:service:WANPPPConnection:1",
    };
    private static final int HTTP_TIMEOUT_MS = 2500;
    private static final int LEASE_SECONDS = 3600;
    private static final String DESCRIPTION = "P2P Minecraft tunnel";
    private static final Pattern SERVICE_BLOCK = Pattern.compile("<(?:\\w+:)?service>(.*?)</(?:\\w+:)?service>",
            Pattern.DOTALL | Pattern.CASE_INSENSITIVE);

    private UpnpClient() {
    }

    record Gateway(InetAddress router, URI controlUrl, String serviceType) {
    }

    static final class UpnpError extends IOException {
        final int code;

        UpnpError(int code, String description) {
            super("UPnP error " + code + (description == null || description.isEmpty() ? "" : " (" + description + ")"));
            this.code = code;
        }
    }

    // ------------------------------------------------------------------ discovery

    /** Finds WAN connection services of UPnP routers on the LAN. Empty if none answered in time. */
    static List<Gateway> discover(int timeoutMs, Consumer<String> log) {
        Set<String> locations = new LinkedHashSet<>();
        try (DatagramSocket socket = new DatagramSocket()) {
            for (int round = 0; round < 2; round++) {
                for (String st : SEARCH_TARGETS) {
                    byte[] msg = ("M-SEARCH * HTTP/1.1\r\n"
                            + "HOST: 239.255.255.250:1900\r\n"
                            + "MAN: \"ssdp:discover\"\r\n"
                            + "MX: 1\r\n"
                            + "ST: " + st + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
                    socket.send(new DatagramPacket(msg, msg.length, SSDP));
                }
                long deadline = System.currentTimeMillis() + timeoutMs / 2;
                byte[] buf = new byte[2048];
                while (true) {
                    long left = deadline - System.currentTimeMillis();
                    if (left <= 0) break;
                    socket.setSoTimeout((int) left);
                    DatagramPacket packet = new DatagramPacket(buf, buf.length);
                    try {
                        socket.receive(packet);
                    } catch (SocketTimeoutException e) {
                        break;
                    }
                    String location = header(new String(packet.getData(), 0, packet.getLength(), StandardCharsets.UTF_8), "location");
                    if (location != null && location.toLowerCase(Locale.ROOT).startsWith("http://")) {
                        locations.add(location);
                    }
                }
                if (!locations.isEmpty()) break;
            }
        } catch (IOException e) {
            log.accept("[P2P] UPnP discovery failed: " + e.getMessage());
            return List.of();
        }

        List<Gateway> gateways = new ArrayList<>();
        int checked = 0;
        for (String location : locations) {
            if (checked++ >= 4) break;
            try {
                URI uri = URI.create(location);
                String xml = httpGet(uri);
                String base = tag(xml, "URLBase");
                URI baseUri = base != null && base.toLowerCase(Locale.ROOT).startsWith("http") ? URI.create(base) : uri;
                InetAddress router = InetAddress.getByName(uri.getHost());
                Matcher m = SERVICE_BLOCK.matcher(xml);
                List<Gateway> ip = new ArrayList<>();
                List<Gateway> ppp = new ArrayList<>();
                while (m.find()) {
                    String block = m.group(1);
                    String type = tag(block, "serviceType");
                    String control = tag(block, "controlURL");
                    if (type == null || control == null) continue;
                    if (type.contains(":WANIPConnection:")) {
                        ip.add(new Gateway(router, baseUri.resolve(control.trim()), type.trim()));
                    } else if (type.contains(":WANPPPConnection:")) {
                        ppp.add(new Gateway(router, baseUri.resolve(control.trim()), type.trim()));
                    }
                }
                gateways.addAll(ip);
                gateways.addAll(ppp);
            } catch (IOException | RuntimeException e) {
                log.accept("[P2P] UPnP: could not read " + location + ": " + e.getMessage());
            }
        }
        return gateways;
    }

    // ------------------------------------------------------------------ mapping

    /** Maps UDP internalPort on the given router. Throws if the router refuses or sits behind another NAT. */
    static PortMapping map(Gateway gw, int internalPort, Consumer<String> log) throws IOException {
        InetAddress internalClient = NetUtil.localAddressToward(gw.router());
        if (internalClient == null) throw new IOException("no local IPv4 route to " + gw.router().getHostAddress());

        String extResp = soap(gw, "GetExternalIPAddress", "");
        InetAddress externalIp = Codec.parseIp(tag(extResp, "NewExternalIPAddress"));
        if (externalIp == null) throw new IOException("router did not report an external IP");
        if (!NetUtil.isPublicIpv4(externalIp)) {
            throw new IOException("router's external address " + externalIp.getHostAddress() + " is not public (double NAT / CGNAT)");
        }

        int externalPort = internalPort;
        int lease = LEASE_SECONDS;
        IOException last = null;
        for (int attempt = 0; attempt < 5; attempt++) {
            try {
                addPortMapping(gw, externalPort, internalPort, internalClient, lease);
                InetSocketAddress external = new InetSocketAddress(externalIp, externalPort);
                log.accept("[P2P] UPnP mapped UDP " + internalClient.getHostAddress() + ":" + internalPort + " -> "
                        + Codec.formatAddress(external) + (lease == 0 ? " (permanent lease)" : " for " + lease + "s")
                        + " via " + gw.controlUrl().getHost());
                UpnpMapping mapping = new UpnpMapping(gw, internalPort, internalClient, external, lease, log);
                mapping.activate(lease);
                return mapping;
            } catch (UpnpError e) {
                last = e;
                switch (e.code) {
                    case 718 -> externalPort = ThreadLocalRandom.current().nextInt(20000, 61000); // port taken
                    case 724 -> externalPort = internalPort;  // SamePortValuesRequired
                    case 725 -> lease = 0;                    // OnlyPermanentLeasesSupported
                    case 402, 501 -> {
                        if (lease == 0) throw e;
                        lease = 0;                            // some firmwares reject any non-zero lease
                    }
                    default -> throw e;
                }
            }
        }
        throw last;
    }

    private static void addPortMapping(Gateway gw, int externalPort, int internalPort, InetAddress client, int lease) throws IOException {
        soap(gw, "AddPortMapping",
                "<NewRemoteHost></NewRemoteHost>"
                        + "<NewExternalPort>" + externalPort + "</NewExternalPort>"
                        + "<NewProtocol>UDP</NewProtocol>"
                        + "<NewInternalPort>" + internalPort + "</NewInternalPort>"
                        + "<NewInternalClient>" + client.getHostAddress() + "</NewInternalClient>"
                        + "<NewEnabled>1</NewEnabled>"
                        + "<NewPortMappingDescription>" + DESCRIPTION + "</NewPortMappingDescription>"
                        + "<NewLeaseDuration>" + lease + "</NewLeaseDuration>");
    }

    private static final class UpnpMapping extends PortMapping {
        private final Gateway gw;
        private final InetAddress client;
        private final int lease;

        UpnpMapping(Gateway gw, int internalPort, InetAddress client, InetSocketAddress external, int lease, Consumer<String> log) {
            super(NatDiscovery.Method.UPNP, internalPort, external, log);
            this.gw = gw;
            this.client = client;
            this.lease = lease;
        }

        @Override
        protected long renew() throws IOException {
            addPortMapping(gw, external().getPort(), internalPort, client, lease);
            return lease;
        }

        @Override
        protected void delete() throws IOException {
            soap(gw, "DeletePortMapping",
                    "<NewRemoteHost></NewRemoteHost>"
                            + "<NewExternalPort>" + external().getPort() + "</NewExternalPort>"
                            + "<NewProtocol>UDP</NewProtocol>");
        }
    }

    // ------------------------------------------------------------------ HTTP / SOAP

    private static String soap(Gateway gw, String action, String args) throws IOException {
        String body = "<?xml version=\"1.0\"?>"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                + "<s:Body><u:" + action + " xmlns:u=\"" + gw.serviceType() + "\">" + args + "</u:" + action + ">"
                + "</s:Body></s:Envelope>";
        HttpURLConnection conn = (HttpURLConnection) gw.controlUrl().toURL().openConnection();
        try {
            conn.setConnectTimeout(HTTP_TIMEOUT_MS);
            conn.setReadTimeout(HTTP_TIMEOUT_MS);
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setDoOutput(true);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
            conn.setRequestProperty("SOAPAction", "\"" + gw.serviceType() + "#" + action + "\"");
            conn.setRequestProperty("Connection", "close");
            byte[] payload = body.getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(payload.length);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(payload);
            }
            int status = conn.getResponseCode();
            if (status == 200) {
                try (InputStream in = conn.getInputStream()) {
                    return new String(in.readNBytes(64 * 1024), StandardCharsets.UTF_8);
                }
            }
            String error = "";
            InputStream err = conn.getErrorStream();
            if (err != null) {
                try (err) {
                    error = new String(err.readNBytes(64 * 1024), StandardCharsets.UTF_8);
                }
            }
            String code = tag(error, "errorCode");
            if (code != null) {
                try {
                    throw new UpnpError(Integer.parseInt(code.trim()), tag(error, "errorDescription"));
                } catch (NumberFormatException ignored) {
                }
            }
            throw new IOException(action + " failed with HTTP " + status);
        } finally {
            conn.disconnect();
        }
    }

    private static String httpGet(URI uri) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) uri.toURL().openConnection();
        try {
            conn.setConnectTimeout(HTTP_TIMEOUT_MS);
            conn.setReadTimeout(HTTP_TIMEOUT_MS);
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            int status = conn.getResponseCode();
            if (status != 200) throw new IOException("HTTP " + status);
            try (InputStream in = conn.getInputStream()) {
                return new String(in.readNBytes(512 * 1024), StandardCharsets.UTF_8);
            }
        } finally {
            conn.disconnect();
        }
    }

    private static String header(String response, String name) {
        for (String line : response.split("\r?\n")) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase(name)) {
                return line.substring(colon + 1).trim();
            }
        }
        return null;
    }

    /** Text content of the first {@code <name>} element (namespace prefix tolerated), or null. */
    static String tag(String xml, String name) {
        if (xml == null) return null;
        Matcher m = Pattern.compile("<(?:\\w+:)?" + Pattern.quote(name) + "(?:\\s[^>]*)?>(.*?)</(?:\\w+:)?" + Pattern.quote(name) + ">",
                Pattern.DOTALL | Pattern.CASE_INSENSITIVE).matcher(xml);
        return m.find() ? m.group(1).trim() : null;
    }
}
