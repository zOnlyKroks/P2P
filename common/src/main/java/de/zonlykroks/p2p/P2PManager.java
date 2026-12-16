package de.zonlykroks.p2p;

import de.zonlykroks.p2p.guest.TunnelGuest;
import de.zonlykroks.p2p.host.TunnelHost;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.network.chat.Component;

import java.net.InetSocketAddress;
import java.util.function.Consumer;

/**
 * Client-side glue between the Minecraft UI/lifecycle and the pure-Java P2P core.
 */
public final class P2PManager {

    private static final Object LOCK = new Object();

    private static volatile TunnelHost host;
    private static volatile TunnelGuest guest;
    private static volatile String inviteCode;
    private static volatile String hostStatus = "Not hosting - open a singleplayer world to LAN to share it";
    private static volatile String guestStatus = "";

    private P2PManager() {
    }

    /** Rendezvous server used for hosting. Override with -Dp2p.rendezvous=host:port. */
    public static InetSocketAddress rendezvous() {
        String property = System.getProperty("p2p.rendezvous", "127.0.0.1:" + Codec.DEFAULT_RENDEZVOUS_PORT);
        InetSocketAddress address = Codec.parseAddress(property);
        if (address == null) {
            address = new InetSocketAddress(property, Codec.DEFAULT_RENDEZVOUS_PORT);
        }
        return address;
    }

    public static String inviteCode() {
        return inviteCode;
    }

    public static String hostStatus() {
        return hostStatus;
    }

    public static String guestStatus() {
        return guestStatus;
    }

    public static boolean isHosting() {
        return host != null;
    }

    /** Called from IntegratedServerMixin whenever the integrated server publishes itself (Open to LAN / publish command). */
    public static void onPublished(int lanPort) {
        synchronized (LOCK) {
            stopHostingInternal(false);
            try {
                InetSocketAddress rendezvous = rendezvous();
                String room = Codec.newRoomCode();
                byte[] token = Codec.newToken();
                TunnelHost started = TunnelHost.start(room, token, rendezvous, lanPort, msg -> Constants.LOG.info(msg));
                host = started;
                inviteCode = Codec.inviteCode(room, token, rendezvous);
                hostStatus = "Hosting room " + Codec.formatRoomCode(room) + " (LAN port " + lanPort + ")";
                String code = inviteCode;
                sendChat("[P2P] World shared! Invite code: " + code);
                Constants.LOG.info("[P2P] invite code: {}", code);
            } catch (Exception e) {
                host = null;
                inviteCode = null;
                hostStatus = "Failed to share world: " + e.getMessage();
                Constants.LOG.error("[P2P] failed to start hosting", e);
                sendChat("[P2P] Failed to share world over P2P: " + e.getMessage());
            }
        }
    }

    /** Called when the integrated server unpublishes itself. */
    public static void onUnpublished() {
        synchronized (LOCK) {
            stopHostingInternal(true);
        }
    }

    public static void stopHosting() {
        synchronized (LOCK) {
            stopHostingInternal(true);
        }
    }

    private static void stopHostingInternal(boolean notify) {
        TunnelHost current = host;
        host = null;
        inviteCode = null;
        hostStatus = "Not hosting - open a singleplayer world to LAN to share it";
        if (current != null) {
            try {
                current.close();
            } catch (RuntimeException e) {
                Constants.LOG.warn("[P2P] error while stopping host", e);
            }
            if (notify) sendChat("[P2P] Stopped sharing the world.");
        }
    }

    public static void disconnectGuest() {
        TunnelGuest current;
        synchronized (LOCK) {
            current = guest;
            guest = null;
            guestStatus = "";
        }
        if (current != null) {
            try {
                current.close();
            } catch (RuntimeException e) {
                Constants.LOG.warn("[P2P] error while closing guest tunnel", e);
            }
        }
    }

    /**
     * Joins a room from an invite code. Network work happens on a virtual thread; the status consumer may be
     * called from any thread. When the tunnel is ready Minecraft is asked to connect to the local loopback proxy.
     */
    public static void join(String rawInvite, Screen parent, Consumer<String> statusSink) {
        Codec.Invite invite = Codec.parseInvite(rawInvite);
        if (invite == null) {
            statusSink.accept("Invalid invite code.");
            return;
        }
        InetSocketAddress rendezvous = invite.rendezvous() != null ? invite.rendezvous() : rendezvous();
        statusSink.accept("Connecting to room " + Codec.formatRoomCode(invite.room()) + " via " + Codec.formatAddress(rendezvous) + "...");

        Thread.startVirtualThread(() -> {
            try {
                disconnectGuest();
                TunnelGuest started = TunnelGuest.connect(invite.room(), invite.token(), rendezvous, false, msg -> Constants.LOG.info(msg));
                synchronized (LOCK) {
                    guest = started;
                    guestStatus = "Connected to room " + Codec.formatRoomCode(invite.room()) + " (proxy 127.0.0.1:" + started.localPort() + ")";
                }
                statusSink.accept("Tunnel ready, connecting to the world...");
                Minecraft minecraft = Minecraft.getInstance();
                minecraft.execute(() -> {
                    String address = "127.0.0.1:" + started.localPort();
                    ServerData serverData = new ServerData("P2P " + Codec.formatRoomCode(invite.room()), address, ServerData.Type.OTHER);
                    ConnectScreen.startConnecting(parent, minecraft, ServerAddress.parseString(address), serverData, false, null);
                });
            } catch (Exception e) {
                Constants.LOG.error("[P2P] join failed", e);
                statusSink.accept("Failed: " + e.getMessage());
            }
        });
    }

    private static void sendChat(String message) {
        Minecraft minecraft = Minecraft.getInstance();
        minecraft.execute(() -> {
            if (minecraft.player != null) {
                minecraft.player.sendSystemMessage(Component.literal(message));
            }
        });
    }
}
