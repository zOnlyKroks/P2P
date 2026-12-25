package de.zonlykroks.p2p;

import de.zonlykroks.p2p.guest.TunnelGuest;
import de.zonlykroks.p2p.host.TunnelHost;
import de.zonlykroks.p2p.nat.NatDiscovery;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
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
    private static volatile Component hostStatus = Component.translatable("p2p.host.status.idle");
    private static volatile Status guestStatus;
    private static int lastLanPort = -1;
    private static String hostPublicIpText = "";
    private static volatile NatState hostNatState = NatState.NONE;

    public enum NatState { SEARCHING, FOUND, NONE }

    public enum StatusKind { INFO, OK, ERROR }

    public record Status(Component text, StatusKind kind) {
        static Status of(StatusKind kind, String key, Object... args) {
            return new Status(Component.translatable(key, args), kind);
        }
    }

    private P2PManager() {
    }

    public static String offerCode() {
        return offerCode;
    }

    public static String replyCode() {
        return replyCode;
    }

    public static Component hostStatus() {
        return hostStatus;
    }

    /** Null when there is no guest session. */
    public static Status guestStatus() {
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
            server.execute(() -> target.connection.disconnect(Component.translatableWithFallback("p2p.kicked", "Kicked by host")));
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
            hostStatus = Component.translatable("p2p.host.status.searching", Codec.formatRoomCode(room));
            started.discoverPublicAddress(P2PConfig.natOptions(), result -> onHostDiscovery(started, result));
        } catch (Exception e) {
            host = null;
            offerCode = null;
            hostNatState = NatState.NONE;
            hostStatus = Component.translatable("p2p.host.status.failed", String.valueOf(e.getMessage()));
            Constants.LOG.error("[P2P] failed to start hosting", e);
            sendChat(hostStatus);
        }
    }

    private static void onHostDiscovery(TunnelHost started, NatDiscovery.Result result) {
        String code;
        synchronized (LOCK) {
            if (host != started) return;
            code = started.offerCode();
            offerCode = code;
            hostNatState = result.found() ? NatState.FOUND : NatState.NONE;
            hostStatus = Component.translatable("p2p.host.status.room", Codec.formatRoomCode(started.room()), describe(result));
        }
        // Chat ends up in latest.log, so the code must only be in the click event, never in the text.
        Component copy = Component.translatable("p2p.chat.copy_offer").withStyle(style -> style
                .withColor(ChatFormatting.GREEN)
                .withClickEvent(new ClickEvent.CopyToClipboard(code))
                .withHoverEvent(new HoverEvent.ShowText(Component.translatable("p2p.host.offer.copy.tooltip"))));
        sendChat(Component.translatable("p2p.chat.shared", copy));
        if (result.symmetric()) {
            sendChat(Component.translatable("p2p.chat.strict_nat"));
        }
        Constants.LOG.info("[P2P] offer code ready for room {}", Codec.formatRoomCode(started.room()));
    }

    private static Component describe(NatDiscovery.Result result) {
        if (!result.found()) return Component.translatable("p2p.nat.none");
        String address = Codec.formatAddress(result.external());
        return switch (result.method()) {
            case DIRECT -> Component.translatable("p2p.nat.direct", address);
            case PCP, NAT_PMP, UPNP -> Component.translatable("p2p.nat.forward", address, result.method().label());
            case STUN -> Component.translatable(result.symmetric() ? "p2p.nat.stun_strict" : "p2p.nat.stun", address);
            case HTTP -> Component.translatable("p2p.nat.web", address);
            case NONE -> Component.literal(address);
        };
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

    /** Returns null on success, otherwise the error to show. */
    public static Component acceptGuestReply(String rawReplyCode) {
        TunnelHost.ReplyError error;
        synchronized (LOCK) {
            if (host == null) return Component.translatable("p2p.host.reply.not_hosting");
            error = host.addGuestReply(rawReplyCode);
        }
        return switch (error) {
            case null -> null;
            case INVALID -> Component.translatable("p2p.host.reply.invalid");
            case WRONG_ROOM -> Component.translatable("p2p.host.reply.wrong_room");
            case WRONG_SESSION -> Component.translatable("p2p.host.reply.wrong_session");
            case DUPLICATE -> Component.translatable("p2p.host.reply.duplicate");
        };
    }

    public static boolean isPreparingReply() {
        return guest != null && replyCode == null;
    }

    public static boolean createReply(String rawOfferCode, String publicIpText, Screen parent, Consumer<Status> statusSink) {
        Codec.PeerCode offer = Codec.parseCode(rawOfferCode);
        if (offer == null || offer.role() != 'A') {
            statusSink.accept(Status.of(StatusKind.ERROR, "p2p.join.invalid_offer"));
            return false;
        }
        InetAddress publicIp = null;
        if (publicIpText != null && !publicIpText.isBlank()) {
            publicIp = Codec.parseIp(publicIpText);
            if (publicIp == null) {
                statusSink.accept(Status.of(StatusKind.ERROR, "p2p.join.invalid_ip"));
                return false;
            }
        }
        disconnectGuest();
        try {
            final Screen connectParent = parent;
            final Consumer<Status> sink = statusSink;
            final String name = Minecraft.getInstance().getUser().getName();
            final String room = offer.room();
            TunnelGuest prepared = TunnelGuest.prepare(room, offer.token(), offer.candidates(), publicIp, name, Constants.LOG::info);
            synchronized (LOCK) {
                guest = prepared;
                replyCode = null;
                guestStatus = Status.of(StatusKind.INFO, "p2p.join.status.searching");
            }
            prepared.discoverPublicAddress(P2PConfig.natOptions(), result -> {
                synchronized (LOCK) {
                    if (guest != prepared) return;
                    replyCode = prepared.replyCode();
                    guestStatus = Status.of(StatusKind.INFO, "p2p.join.status.waiting");
                }
                sink.accept(Status.of(StatusKind.OK, "p2p.join.status.ready", describe(result)));
            });
            prepared.setOnHostReady(() -> onHostReady(prepared, room, connectParent, sink));
            prepared.setOnConnected(remote -> onGuestConnected(prepared, remote, sink));
            prepared.setOnConnectionFailed(() -> updateGuest(prepared, sink, Status.of(StatusKind.ERROR, "p2p.join.status.failed")));
            prepared.setOnDisconnected(() -> updateGuest(prepared, sink, Status.of(StatusKind.ERROR, "p2p.join.status.disconnected")));
            return true;
        } catch (Exception e) {
            Constants.LOG.error("[P2P] could not prepare reply", e);
            statusSink.accept(Status.of(StatusKind.ERROR, "p2p.join.error", String.valueOf(e.getMessage())));
            return false;
        }
    }

    private static boolean updateGuest(TunnelGuest prepared, Consumer<Status> sink, Status status) {
        synchronized (LOCK) {
            if (guest != prepared) return false;
            guestStatus = status;
        }
        sink.accept(status);
        return true;
    }

    private static void onHostReady(TunnelGuest prepared, String room, Screen parent, Consumer<Status> sink) {
        if (!updateGuest(prepared, sink, Status.of(StatusKind.OK, "p2p.join.status.accepted"))) return;
        Minecraft minecraft = Minecraft.getInstance();
        minecraft.execute(() -> {
            String address = "127.0.0.1:" + prepared.localPort();
            ServerData serverData = new ServerData("P2P " + Codec.formatRoomCode(room), address, ServerData.Type.OTHER);
            ConnectScreen.startConnecting(parent, minecraft, ServerAddress.parseString(address), serverData, false, null);
        });
    }

    private static void onGuestConnected(TunnelGuest prepared, InetSocketAddress remote, Consumer<Status> sink) {
        updateGuest(prepared, sink, remote == null
                ? Status.of(StatusKind.OK, "p2p.join.status.connected")
                : Status.of(StatusKind.OK, "p2p.join.status.connected_to", Codec.formatAddress(remote)));
    }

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
        hostStatus = Component.translatable("p2p.host.status.idle");
        hostNatState = NatState.NONE;
        if (current != null) {
            try {
                current.close();
            } catch (RuntimeException e) {
                Constants.LOG.warn("[P2P] error while stopping host", e);
            }
            if (notify) sendChat(Component.translatable("p2p.chat.stopped"));
        }
    }

    public static void disconnectGuest() {
        TunnelGuest current;
        synchronized (LOCK) {
            current = guest;
            guest = null;
            replyCode = null;
            guestStatus = null;
        }
        if (current != null) {
            try {
                current.close();
            } catch (RuntimeException e) {
                Constants.LOG.warn("[P2P] error while closing guest tunnel", e);
            }
        }
    }

    private static void sendChat(Component message) {
        Minecraft minecraft = Minecraft.getInstance();
        minecraft.execute(() -> {
            if (minecraft.player != null) {
                minecraft.player.sendSystemMessage(Component.literal("[P2P] ").append(message));
            }
        });
    }
}
