package de.zonlykroks.p2p.client;

import de.zonlykroks.p2p.P2PConfig;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import org.jspecify.annotations.NonNull;

import java.util.List;

/**
 * Settings screen, opened from ModMenu (Fabric), the NeoForge mod list, or the P2P screen's Settings button.
 * Toggles which public address discovery methods are allowed and the LAN player cap.
 */
public class P2PConfigScreen extends Screen {

    private static final int HEADER_HEIGHT = 33;
    private static final int FOOTER_HEIGHT = 33;
    private static final int ROW_WIDTH = 310;

    private final Screen parent;
    private boolean pcp;
    private boolean upnp;
    private boolean publicServices;
    private List<FormattedCharSequence> noteLines = List.of();
    private int noteY;
    private int maxPlayersY;
    private int maxPlayersX0;
    private int maxPlayersX1;

    public P2PConfigScreen(Screen parent) {
        super(Component.literal("P2P Settings"));
        this.parent = parent;
        this.pcp = P2PConfig.isNatPcp();
        this.upnp = P2PConfig.isNatUpnp();
        this.publicServices = P2PConfig.isNatPublicServices();
    }

    @Override
    protected void init() {
        int width = Math.min(ROW_WIDTH, this.width - 20);
        int x = (this.width - width) / 2;
        int y = HEADER_HEIGHT + 12;

        addRenderableWidget(CycleButton.onOffBuilder(pcp)
                .withTooltip(v -> Tooltip.create(Component.literal(
                        "Ask your router for a UDP port forward using PCP, or NAT-PMP if PCP is not supported. "
                                + "Only talks to your router. The forward is removed when you stop.")))
                .create(x, y, width, 20, Component.literal("Router port forward (PCP / NAT-PMP)"), (b, v) -> {
                    pcp = v;
                    save();
                }));
        y += 24;

        addRenderableWidget(CycleButton.onOffBuilder(upnp)
                .withTooltip(v -> Tooltip.create(Component.literal(
                        "Ask your router for a UDP port forward using UPnP. Only talks to devices on your network. "
                                + "The forward is removed when you stop.")))
                .create(x, y, width, 20, Component.literal("Router port forward (UPnP)"), (b, v) -> {
                    upnp = v;
                    save();
                }));
        y += 24;

        addRenderableWidget(CycleButton.onOffBuilder(publicServices)
                .withTooltip(v -> Tooltip.create(Component.literal(
                        "If the router cannot help, ask public STUN servers (Cloudflare, Google) or a "
                                + "what-is-my-IP website for your public address. These services see your IP address.")))
                .create(x, y, width, 20, Component.literal("Public IP services (STUN)"), (b, v) -> {
                    publicServices = v;
                    save();
                }));
        y += 24;

        addRenderableWidget(Button.builder(Component.literal("-"), b -> P2PConfig.setMaxPlayers(P2PConfig.getMaxPlayers() - 1))
                .bounds(x, y, 20, 20).build());
        addRenderableWidget(Button.builder(Component.literal("+"), b -> P2PConfig.setMaxPlayers(P2PConfig.getMaxPlayers() + 1))
                .bounds(x + width - 20, y, 20, 20).build());
        maxPlayersY = y;
        maxPlayersX0 = x + 22;
        maxPlayersX1 = x + width - 22;
        y += 32;

        noteY = y;
        noteLines = this.font.split(Component.literal(
                "Changes apply the next time you open to LAN or create a reply code. "
                        + "With everything off, friends can only reach you on the same network, over IPv6, "
                        + "or through the public IPv4 you type in yourself."), width);

        addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, b -> onClose())
                .bounds(this.width / 2 - 100, this.height - FOOTER_HEIGHT + 7, 200, 20).build());
    }

    private void save() {
        P2PConfig.setNat(pcp, upnp, publicServices);
    }

    @Override
    public void extractRenderState(@NonNull GuiGraphicsExtractor graphics) {
        Screen.extractListSeparators(graphics, 0, HEADER_HEIGHT, this.height - FOOTER_HEIGHT, this.width, 2, this.minecraft.level != null);
        graphics.fill(maxPlayersX0, maxPlayersY, maxPlayersX1, maxPlayersY + 20, 0x80000000);
        graphics.outline(maxPlayersX0, maxPlayersY, maxPlayersX1 - maxPlayersX0, 20, 0x40FFFFFF);
        super.extractRenderState(graphics);
        graphics.centeredText(this.font, this.title, this.width / 2, (HEADER_HEIGHT - 9) / 2, 0xFFFFFFFF);
        graphics.centeredText(this.font, Component.literal("Max players: " + P2PConfig.getMaxPlayers()),
                (maxPlayersX0 + maxPlayersX1) / 2, maxPlayersY + 6, 0xFFFFFFFF);
        for (int i = 0; i < noteLines.size(); i++) {
            graphics.centeredText(this.font, noteLines.get(i), this.width / 2, noteY + i * 10, 0xFFA0A0A0);
        }
    }

    @Override
    public void onClose() {
        save();
        this.minecraft.setScreenAndShow(parent);
    }
}
