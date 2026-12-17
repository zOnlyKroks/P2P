package de.zonlykroks.p2p.nat;

import de.zonlykroks.p2p.Codec;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * A UDP port forward on the local router (PCP, NAT-PMP or UPnP). Renews itself before the lease runs out and
 * removes the forward on {@link #close()}. Mappings still open when the JVM exits are removed by a shutdown hook.
 */
public abstract class PortMapping implements AutoCloseable {

    private static final Set<PortMapping> ACTIVE = ConcurrentHashMap.newKeySet();
    private static volatile boolean hookInstalled;

    private final NatDiscovery.Method method;
    protected final int internalPort;
    protected final Consumer<String> log;
    private volatile InetSocketAddress external;
    private volatile boolean closed;
    private Thread renewThread;

    protected PortMapping(NatDiscovery.Method method, int internalPort, InetSocketAddress external, Consumer<String> log) {
        this.method = method;
        this.internalPort = internalPort;
        this.external = external;
        this.log = log;
    }

    public NatDiscovery.Method method() {
        return method;
    }

    /** Public address:port that forwards to our tunnel socket. */
    public InetSocketAddress external() {
        return external;
    }

    protected void updateExternal(InetSocketAddress address) {
        if (address != null && !Codec.sameAddress(address, external)) {
            log.accept("[P2P] " + method.label() + " mapping moved to " + Codec.formatAddress(address));
            external = address;
        }
    }

    /** Refreshes the lease; returns the granted lifetime in seconds (0 = permanent). */
    protected abstract long renew() throws IOException;

    /** Removes the forward from the router. */
    protected abstract void delete() throws IOException;

    /** Registers for cleanup and starts the renewal loop for the given lease. */
    final void activate(long lifetimeSeconds) {
        ACTIVE.add(this);
        installHook();
        renewThread = Thread.startVirtualThread(() -> renewLoop(lifetimeSeconds));
    }

    private void renewLoop(long lifetimeSeconds) {
        long lifetime = lifetimeSeconds;
        while (!closed && lifetime > 0) {
            long waitMs = Math.max(30, lifetime / 2) * 1000L;
            try {
                Thread.sleep(waitMs);
            } catch (InterruptedException e) {
                return;
            }
            if (closed) return;
            try {
                lifetime = renew();
            } catch (IOException | RuntimeException e) {
                log.accept("[P2P] could not renew " + method.label() + " mapping: " + e.getMessage() + " (retrying)");
                lifetime = 120;
            }
        }
    }

    /** Stops renewing and removes the forward in the background. */
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        if (renewThread != null) renewThread.interrupt();
        Thread.startVirtualThread(this::deleteNow);
    }

    /** Like {@link #close()} but removes the forward on the calling thread before returning. */
    public void closeAndWait() {
        if (closed) return;
        closed = true;
        if (renewThread != null) renewThread.interrupt();
        deleteNow();
    }

    private void deleteNow() {
        if (!ACTIVE.remove(this)) return;
        try {
            delete();
            log.accept("[P2P] removed " + method.label() + " port mapping " + Codec.formatAddress(external));
        } catch (IOException | RuntimeException e) {
            log.accept("[P2P] could not remove " + method.label() + " port mapping: " + e.getMessage());
        }
    }

    private static void installHook() {
        if (hookInstalled) return;
        synchronized (ACTIVE) {
            if (hookInstalled) return;
            hookInstalled = true;
            try {
                Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                    for (PortMapping mapping : ACTIVE.toArray(new PortMapping[0])) {
                        mapping.closed = true;
                        mapping.deleteNow();
                    }
                }, "p2p-port-mapping-cleanup"));
            } catch (IllegalStateException | SecurityException ignored) {
                // JVM already shutting down
            }
        }
    }
}
