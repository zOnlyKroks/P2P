package de.zonlykroks.p2p.nat;

import de.zonlykroks.p2p.Codec;
import de.zonlykroks.p2p.transport.TunnelEndpoint;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.function.Consumer;

/**
 * Finds a public address:port for a tunnel socket, trying in order:
 * <ol>
 *     <li>a public IPv4 on a local interface (no NAT at all),</li>
 *     <li>PCP, falling back to NAT-PMP, on the default gateway (router-local, creates a port forward),</li>
 *     <li>UPnP IGD on the LAN (router-local, creates a port forward),</li>
 *     <li>public internet services: STUN from the tunnel socket, then HTTPS "what is my IP".</li>
 * </ol>
 * Each step can be switched off through {@link Options}.
 */
public final class NatDiscovery {

    private NatDiscovery() {
    }

    public record Options(boolean pcp, boolean upnp, boolean publicServices) {}

    public enum Method {
        DIRECT("public interface"),
        PCP("PCP"),
        NAT_PMP("NAT-PMP"),
        UPNP("UPnP"),
        STUN("STUN"),
        HTTP("web lookup"),
        NONE("none");

        private final String label;

        Method(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /**
     * @param external   public address to advertise, or null
     * @param mapping    router port forward owned by the caller (close it when done), or null
     * @param portGuessed the port is our local port, assumed preserved by the NAT (web lookup only)
     * @param symmetric  STUN saw different mappings per destination: hole punching will likely fail
     */
    public record Result(Method method, InetSocketAddress external, PortMapping mapping, boolean portGuessed, boolean symmetric) {
        static final Result NOTHING = new Result(Method.NONE, null, null, false, false);

        public boolean found() {
            return external != null;
        }

        /** Short human-readable summary for UI/status lines. */
        public String summary() {
            if (!found()) return "no public address found";
            String addr = Codec.formatAddress(external);
            return switch (method) {
                case DIRECT -> addr + " (no NAT)";
                case PCP, NAT_PMP, UPNP -> addr + " (" + method.label() + " port forward)";
                case STUN -> addr + (symmetric ? " (STUN, strict NAT)" : " (STUN)");
                case HTTP -> addr + " (web lookup, port guessed)";
                case NONE -> addr;
            };
        }
    }

    /** Blocking; typically finishes within a few seconds. Never throws. */
    public static Result discover(TunnelEndpoint endpoint, Options options, Consumer<String> log) {
        int port = endpoint.localPort();
        try {
            InetAddress direct = NetUtil.publicInterfaceAddress();
            if (direct != null) {
                log.accept("[P2P] this machine has a public IPv4 (" + direct.getHostAddress() + "), no NAT traversal needed");
                return new Result(Method.DIRECT, new InetSocketAddress(direct, port), null, false, false);
            }

            if (options.pcp()) {
                List<InetAddress> gateways = NetUtil.defaultGateways();
                if (gateways.isEmpty()) log.accept("[P2P] PCP: no default gateway found");
                int tried = 0;
                for (InetAddress gateway : gateways) {
                    if (tried++ >= 3) break;
                    PortMapping mapping = PcpClient.map(gateway, port, log);
                    if (mapping != null) {
                        return new Result(mapping.method(), mapping.external(), mapping, false, false);
                    }
                }
            }

            if (options.upnp()) {
                List<UpnpClient.Gateway> gateways = UpnpClient.discover(1500, log);
                if (gateways.isEmpty()) log.accept("[P2P] UPnP: no internet gateway device answered");
                for (UpnpClient.Gateway gateway : gateways) {
                    try {
                        PortMapping mapping = UpnpClient.map(gateway, port, log);
                        return new Result(Method.UPNP, mapping.external(), mapping, false, false);
                    } catch (Exception e) {
                        log.accept("[P2P] UPnP mapping failed on " + gateway.controlUrl().getHost() + ": " + e.getMessage());
                    }
                }
            }

            if (options.publicServices()) {
                PublicServices.StunResult stun = PublicServices.stun(endpoint, log);
                if (stun != null && NetUtil.isPublicIpv4(stun.mapped().getAddress())) {
                    return new Result(Method.STUN, stun.mapped(), null, false, stun.symmetric());
                }
                InetAddress ip = PublicServices.httpPublicIp(log);
                if (ip != null) {
                    return new Result(Method.HTTP, new InetSocketAddress(ip, port), null, true, false);
                }
            }
        } catch (RuntimeException e) {
            log.accept("[P2P] public address discovery failed: " + e);
        }
        log.accept("[P2P] no public address found; friends must be on the same network or reachable over IPv6");
        return Result.NOTHING;
    }
}
