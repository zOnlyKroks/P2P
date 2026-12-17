package de.zonlykroks.p2p;

import de.zonlykroks.p2p.guest.TunnelGuest;
import de.zonlykroks.p2p.host.TunnelHost;
import de.zonlykroks.p2p.nat.NatDiscovery;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.HttpUtil;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

public final class P2PManager {

    private static final Object LOCK = new Object();

    private static volatile TunnelHost host;
    private static volatile TunnelGuest guest;
    private static volatile String offerCode;
    private static volatile String replyCode;
    private static volatile String hostStatus = "Not hosting - open a singleplayer world to LAN to share it";
    private static volatile String guestStatus = "";
    private static int lastLanPort = -1;
    private static String hostPublicIpText = "";
    private static volatile NatState hostNatState = NatState.NONE;

    /** Progress of the host's public address discovery, for UI colouring. */
    public enum NatState { SEARCHING, FOUND, NONE }

    private P2PManager() {
    }

    public static String offerCode() {
        return offerCode;
    }

    public static String replyCode() {
        return replyCode;
    }

    public static String hostStatus() {
        return hostStatus;
    }

    public static String guestStatus() {
        return guestStatus;
    }

    public static NatState hostNatState() {
        return hostNatState;
    }

    public static String hostPublicIpText() {
        return hostPublicIpText;
    }

    public static boolean isHosting() {
        return host != null;
    }

    public static List<TunnelHost.GuestInfo> hostGuests() {
        TunnelHost current = host;
        return current == null ? List.of() : current.guests();
    }

    public static boolean removeGuest(long guestId) {
        synchronized (LOCK) {
            return host != null && host.removeGuest(guestId);
        }
    }

    public static int maxPlayers() {
        return P2PConfig.getMaxPlayers();
    }

    public static void setMaxPlayers(int value) {
        P2PConfig.setMaxPlayers(value);
    }

    // ------------------------------------------------------------------ in-world LAN control

    private static IntegratedServer integratedServer() {
        Minecraft minecraft = Minecraft.getInstance();
        if (!minecraft.hasSingleplayerServer()) return null;
        return minecraft.getSingleplayerServer();
    }

    public static boolean isSingleplayerWorld() {
        return integratedServer() != null;
    }

    public static boolean isLanPublished() {
        IntegratedServer server = integratedServer();
        return server != null && server.isPublished();
    }

    public static boolean openLan() {
        IntegratedServer server = integratedServer();
        if (server == null) return false;
        if (server.isPublished()) return true;
        try {
            return server.publishServer(MinecraftServer.MultiplayerScope.LAN, HttpUtil.getAvailablePort());
        } catch (RuntimeException e) {
            Constants.LOG.error("[P2P] failed to open LAN", e);
            return false;
        }
    }

    public static boolean closeLan() {
        IntegratedServer server = integratedServer();
        if (server == null || !server.isPublished()) return false;
        boolean closed = server.unpublishServer();
        if (closed) onUnpublished();
        return closed;
    }

    public record OnlinePlayer(String name) {
    }

    public static List<OnlinePlayer> onlinePlayers() {
        IntegratedServer server = integratedServer();
        if (server == null) return List.of();
        List<OnlinePlayer> out = new ArrayList<>();
        try {
            Minecraft minecraft = Minecraft.getInstance();
            UUID selfId = minecraft.player != null ? minecraft.player.getUUID() : null;
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (selfId != null && selfId.equals(player.getUUID())) continue;
                out.add(new OnlinePlayer(player.getScoreboardName()));
            }
        } catch (RuntimeException e) {
            Constants.LOG.warn("[P2P] could not list online players: {}", e.getMessage());
        }
        return out;
    }

    public static boolean kickPlayer(String name) {
        IntegratedServer server = integratedServer();
        if (server == null) return false;
        try {
            ServerPlayer target = server.getPlayerList().getPlayerByName(name);
            if (target == null) return false;
            server.execute(() -> target.connection.disconnect(Component.literal("Kicked by host")));
            return true;
        } catch (RuntimeException e) {
            Constants.LOG.warn("[P2P] could not kick {}: {}", name, e.getMessage());
            return false;
        }
    }

    public static void onPublished(int lanPort) {
        synchronized (LOCK) {
            lastLanPort = lanPort;
            hostPublicIpText = "";
            startHostingLocked(null);
        }
    }

    private static void startHostingLocked(InetAddress publicIp) {
        stopHostingInternal(false);
        try {
            String room = Codec.newRoomCode();
            byte[] token = Codec.newToken();
            TunnelHost started = TunnelHost.start(room, token, lastLanPort, publicIp, Constants.LOG::info);
            host = started;
            offerCode = started.offerCode();
            hostNatState = NatState.SEARCHING;
            hostStatus = "Room " + Codec.formatRoomCode(room) + " - finding public address...";
            started.discoverPublicAddress(P2PConfig.natOptions(), result -> onHostDiscovery(started, result));
        } catch (Exception e) {
            host = null;
            offerCode = null;
            hostNatState = NatState.NONE;
            hostStatus = "Failed to share world: " + e.getMessage();
            Constants.LOG.error("[P2P] failed to start hosting", e);
            sendChat("[P2P] Failed to share world over P2P: " + e.getMessage());
        }
    }

    private static void onHostDiscovery(TunnelHost started, NatDiscovery.Result result) {
        String code;
        synchronized (LOCK) {
            if (host != started) return;
            code = started.offerCode();
            offerCode = code;
            hostNatState = result.found() ? NatState.FOUND : NatState.NONE;
            hostStatus = "Room " + Codec.formatRoomCode(started.room()) + " - " + result.summary();
        }
        sendChat("[P2P] World shared! Offer code: " + code);
        if (result.symmetric()) {
            sendChat("[P2P] Your router uses strict (symmetric) NAT; friends outside your network may not be able to connect.");
        }
        Constants.LOG.info("[P2P] offer code: {}", code);
    }

    public static boolean updateHostPublicIp(String raw) {
        synchronized (LOCK) {
            if (host == null || lastLanPort <= 0) return false;
            InetAddress address = null;
            if (raw != null && !raw.isBlank()) {
                address = Codec.parseIp(raw);
                if (address == null) return false;
            }
            hostPublicIpText = address == null ? "" : address.getHostAddress();
            startHostingLocked(address);
            return true;
        }
    }

    public static String acceptGuestReply(String rawReplyCode) {
        synchronized (LOCK) {
            if (host == null) return "Not hosting.";
            return host.addGuestReply(rawReplyCode);
        }
    }

    public static boolean isPreparingReply() {
        return guest != null && replyCode == null;
    }

    public static boolean createReply(String rawOfferCode, String publicIpText, Screen parent, Consumer<String> statusSink) {
        Codec.PeerCode offer = Codec.parseCode(rawOfferCode);
        if (offer == null || offer.role() != 'A') {
            statusSink.accept("Invalid offer code (expected a P2PA-... code from the host).");
            return false;
        }
        InetAddress publicIp = null;
        if (publicIpText != null && !publicIpText.isBlank()) {
            publicIp = Codec.parseIp(publicIpText);
            if (publicIp == null) {
                statusSink.accept("Invalid public IP address.");
                return false;
            }
        }
        disconnectGuest();
        try {
            final Screen connectParent = parent;
            final Consumer<String> sink = statusSink;
            final String room = offer.room();
            TunnelGuest prepared = TunnelGuest.prepare(room, offer.token(), offer.candidates(), publicIp, Constants.LOG::info);
            synchronized (LOCK) {
                guest = prepared;
                replyCode = null;
                guestStatus = "Finding your public address...";
            }
            prepared.discoverPublicAddress(P2PConfig.natOptions(), result -> {
                synchronized (LOCK) {
                    if (guest != prepared) return;
                    replyCode = prepared.replyCode();
                    guestStatus = "Waiting for the host to accept your reply code...";
                }
                sink.accept("Reply code ready - public address: " + result.summary() + ".");
            });
            prepared.setOnHostReady(() -> onHostReady(prepared, room, connectParent, sink));
            prepared.setOnConnected(remote -> onGuestConnected(prepared, remote, sink));
            prepared.setOnConnectionFailed(reason -> onGuestConnectionFailed(prepared, reason, sink));
            prepared.setOnDisconnected(() -> onGuestDisconnected(prepared, sink));
            return true;
        } catch (Exception e) {
            Constants.LOG.error("[P2P] could not prepare reply", e);
            statusSink.accept("Failed: " + e.getMessage());
            return false;
        }
    }

    private static void onHostReady(TunnelGuest prepared, String room, Screen parent, Consumer<String> sink) {
        synchronized (LOCK) {
            if (guest != prepared) return;
            guestStatus = "Host accepted - connecting, waiting for the tunnel handshake...";
        }
        sink.accept("Host accepted, connecting to the world...");
        Minecraft minecraft = Minecraft.getInstance();
        minecraft.execute(() -> {
            String address = "127.0.0.1:" + prepared.localPort();
            ServerData serverData = new ServerData("P2P " + Codec.formatRoomCode(room), address, ServerData.Type.OTHER);
            ConnectScreen.startConnecting(parent, minecraft, ServerAddress.parseString(address), serverData, false, null);
        });
    }

    private static void onGuestConnected(TunnelGuest prepared, InetSocketAddress remote, Consumer<String> sink) {
        synchronized (LOCK) {
            if (guest != prepared) return;
            guestStatus = "Connected to the host" + (remote != null ? " (" + Codec.formatAddress(remote) + ")." : ".");
        }
        sink.accept("Connected to the host via P2P" + (remote != null ? " (" + Codec.formatAddress(remote) + ")." : "."));
    }

    private static void onGuestConnectionFailed(TunnelGuest prepared, String reason, Consumer<String> sink) {
        synchronized (LOCK) {
            if (guest != prepared) return;
            guestStatus = "Connection failed - " + reason + ".";
        }
        sink.accept("Connection failed: " + reason + ".");
    }

    private static void onGuestDisconnected(TunnelGuest prepared, Consumer<String> sink) {
        synchronized (LOCK) {
            if (guest != prepared) return;
            guestStatus = "Disconnected from the host.";
        }
        sink.accept("Disconnected from the host.");
    }

    /** Called when the integrated server unpublishes itself. */
    public static void onUnpublished() {
        synchronized (LOCK) {
            lastLanPort = -1;
            hostPublicIpText = "";
            stopHostingInternal(true);
        }
    }

    private static void stopHostingInternal(boolean notify) {
        TunnelHost current = host;
        host = null;
        offerCode = null;
        hostStatus = "Not hosting - open a singleplayer world to LAN to share it";
        hostNatState = NatState.NONE;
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
            replyCode = null;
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

    private static void sendChat(String message) {
        Minecraft minecraft = Minecraft.getInstance();
        minecraft.execute(() -> {
            if (minecraft.player != null) {
                minecraft.player.sendSystemMessage(Component.literal(message));
            }
        });
    }
}
