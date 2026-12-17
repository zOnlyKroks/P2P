package de.zonlykroks.p2p.tools;

import de.zonlykroks.p2p.Codec;
import de.zonlykroks.p2p.nat.NatDiscovery;
import de.zonlykroks.p2p.transport.TunnelEndpoint;

import java.util.Locale;
import java.util.Set;

/**
 * Runs public address discovery once on this machine and prints what was found, then removes any router port
 * forward it created. Usage: {@code ./gradlew :core:natProbe [-Pmethods=pcp,upnp,public]}.
 */
public final class NatProbe {

    private NatProbe() {
    }

    static void main(String[] args) throws Exception {
        Set<String> methods = Set.of((args.length > 0 ? args[0] : "pcp,upnp,public").toLowerCase(Locale.ROOT).split(","));
        NatDiscovery.Options options = new NatDiscovery.Options(
                methods.contains("pcp"), methods.contains("upnp"), methods.contains("public"));
        System.out.println("[natprobe] methods: " + options);

        try (TunnelEndpoint endpoint = new TunnelEndpoint(Codec.newToken())) {
            endpoint.setLogListener(s -> System.out.println("  " + s));
            endpoint.start();
            System.out.println("[natprobe] tunnel socket on UDP " + endpoint.localPort());
            long start = System.currentTimeMillis();
            NatDiscovery.Result result = NatDiscovery.discover(endpoint, options, s -> System.out.println("  " + s));
            long took = System.currentTimeMillis() - start;
            System.out.println("[natprobe] method:  " + result.method().label());
            System.out.println("[natprobe] result:  " + result.summary());
            System.out.println("[natprobe] took:    " + took + " ms");
            if (result.mapping() != null) {
                result.mapping().closeAndWait();
            }
        }
    }
}
