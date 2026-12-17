package de.zonlykroks.p2p;

import de.zonlykroks.p2p.nat.NatDiscovery;
import de.zonlykroks.p2p.platform.Services;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * Persistent mod settings stored in {@code config/p2p.properties}:
 * <ul>
 *     <li>{@code maxPlayers}: player cap of the integrated LAN server (overrides vanilla's hard-coded 8)</li>
 *     <li>{@code natPcp}: ask the router for a port forward via PCP / NAT-PMP</li>
 *     <li>{@code natUpnp}: ask the router for a port forward via UPnP</li>
 *     <li>{@code natPublicServices}: fall back to public STUN / "what is my IP" services</li>
 * </ul>
 */
public final class P2PConfig {

    public static final int MIN_MAX_PLAYERS = 2;
    public static final int MAX_MAX_PLAYERS = 100;
    public static final int DEFAULT_MAX_PLAYERS = 8;

    private static final Object LOCK = new Object();
    private static boolean loaded;
    private static int maxPlayers = DEFAULT_MAX_PLAYERS;
    private static boolean natPcp = true;
    private static boolean natUpnp = true;
    private static boolean natPublicServices = true;

    private P2PConfig() {
    }

    private static Path file() {
        return Services.PLATFORM.getConfigDirectory().resolve("p2p.properties");
    }

    public static void load() {
        synchronized (LOCK) {
            loaded = true;
            Properties properties = new Properties();
            Path path = file();
            if (Files.isRegularFile(path)) {
                try (InputStream in = Files.newInputStream(path)) {
                    properties.load(in);
                } catch (IOException e) {
                    Constants.LOG.warn("[P2P] could not read {}: {}", path, e.getMessage());
                }
            }
            int parsed = DEFAULT_MAX_PLAYERS;
            String raw = properties.getProperty("maxPlayers");
            if (raw != null) {
                try {
                    parsed = Integer.parseInt(raw.trim());
                } catch (NumberFormatException e) {
                    Constants.LOG.warn("[P2P] invalid maxPlayers '{}' in {}", raw, path);
                }
            }
            maxPlayers = clamp(parsed);
            natPcp = bool(properties, "natPcp", true);
            natUpnp = bool(properties, "natUpnp", true);
            natPublicServices = bool(properties, "natPublicServices", true);
        }
    }

    private static boolean bool(Properties properties, String key, boolean fallback) {
        String raw = properties.getProperty(key);
        if (raw == null) return fallback;
        return switch (raw.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "true", "yes", "on", "1" -> true;
            case "false", "no", "off", "0" -> false;
            default -> fallback;
        };
    }

    private static void ensureLoaded() {
        if (!loaded) load();
    }

    public static int getMaxPlayers() {
        synchronized (LOCK) {
            ensureLoaded();
            return maxPlayers;
        }
    }

    public static void setMaxPlayers(int value) {
        synchronized (LOCK) {
            ensureLoaded();
            maxPlayers = clamp(value);
            saveLocked();
        }
    }

    public static boolean isNatPcp() {
        synchronized (LOCK) {
            ensureLoaded();
            return natPcp;
        }
    }

    public static boolean isNatUpnp() {
        synchronized (LOCK) {
            ensureLoaded();
            return natUpnp;
        }
    }

    public static boolean isNatPublicServices() {
        synchronized (LOCK) {
            ensureLoaded();
            return natPublicServices;
        }
    }

    /** Updates the public address discovery switches and saves. */
    public static void setNat(boolean pcp, boolean upnp, boolean publicServices) {
        synchronized (LOCK) {
            ensureLoaded();
            natPcp = pcp;
            natUpnp = upnp;
            natPublicServices = publicServices;
            saveLocked();
        }
    }

    /** Discovery options for the next host / guest session. */
    public static NatDiscovery.Options natOptions() {
        synchronized (LOCK) {
            ensureLoaded();
            return new NatDiscovery.Options(natPcp, natUpnp, natPublicServices);
        }
    }

    private static int clamp(int value) {
        return Math.max(MIN_MAX_PLAYERS, Math.min(MAX_MAX_PLAYERS, value));
    }

    private static void saveLocked() {
        Path path = file();
        Properties properties = new Properties();
        properties.setProperty("maxPlayers", Integer.toString(maxPlayers));
        properties.setProperty("natPcp", Boolean.toString(natPcp));
        properties.setProperty("natUpnp", Boolean.toString(natUpnp));
        properties.setProperty("natPublicServices", Boolean.toString(natPublicServices));
        try {
            Path parent = path.getParent();
            if (parent != null) Files.createDirectories(parent);
            try (OutputStream out = Files.newOutputStream(path)) {
                properties.store(out, "P2P settings");
            }
        } catch (IOException e) {
            Constants.LOG.warn("[P2P] could not save {}: {}", path, e.getMessage());
        }
    }
}
