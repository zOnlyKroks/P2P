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

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Settings screen, opened from ModMenu (Fabric), the NeoForge mod list, or the P2P screen's Settings button.
 * Toggles which public address discovery methods are allowed and the LAN player cap.
 */
public class P2PConfigScreen extends Screen {

    private static final int HEADER_HEIGHT = 33;
    private static final int FOOTER_HEIGHT = 33;
    private static final int ROW_WIDTH = 320;
    private static final int CARD_PAD = 8;

    private static final int COLOR_TITLE = 0xFFFFFFFF;
    private static final int COLOR_LABEL = 0xFFA8A8A8;
    private static final int COLOR_ACCENT = 0xFF65D96B;
    private static final int PANEL_FILL = 0xB0000000;
    private static final int PANEL_BORDER = 0x38FFFFFF;
    private static final int INNER_FILL = 0x90000000;

    private record Panel(int x0, int y0, int x1, int y1, int fill, int border) {
    }

    private final Screen parent;
    private final List<Panel> panels = new ArrayList<>();
    private final List<Consumer<GuiGraphicsExtractor>> foregroundOps = new ArrayList<>();
    private boolean pcp;
    private boolean upnp;
    private boolean publicServices;

    public P2PConfigScreen(Screen parent) {
        super(Component.literal("P2P Settings"));
        this.parent = parent;
        this.pcp = P2PConfig.isNatPcp();
        this.upnp = P2PConfig.isNatUpnp();
        this.publicServices = P2PConfig.isNatPublicServices();
    }

    @Override
    protected void init() {
        panels.clear();
        foregroundOps.clear();

        int width = Math.min(ROW_WIDTH, this.width - 24);
        int x = (this.width - width) / 2;
        int right = x + width;
        int y = HEADER_HEIGHT + 10;

        addSectionTitle(x, y, "Public address discovery");
        y += 12;
        List<FormattedCharSequence> descLines = this.font.split(Component.literal(
                "How your public address is found when you host or join. Turn off any method you don't want to use."), width);
        addWrappedText(x, y, width, descLines, COLOR_LABEL);
        y += descLines.size() * 10 + 6;

        int cardTop = y;
        int innerX = x + CARD_PAD;
        int innerWidth = width - CARD_PAD * 2;
        int btnY1 = cardTop + CARD_PAD;
        int btnY2 = btnY1 + 24;
        int btnY3 = btnY2 + 24;
        int cardBottom = btnY3 + 20 + CARD_PAD;
        addPanel(x, cardTop, right, cardBottom, PANEL_FILL, PANEL_BORDER);

        addRenderableWidget(CycleButton.onOffBuilder(pcp)
                .withTooltip(v -> Tooltip.create(Component.literal(
                        "Ask your router for a UDP port forward using PCP, or NAT-PMP if PCP is not supported. "
                                + "Only talks to your router. The forward is removed when you stop.")))
                .create(innerX, btnY1, innerWidth, 20, Component.literal("PCP / NAT-PMP port forward"), (b, v) -> {
                    pcp = v;
                    save();
                }));

        addRenderableWidget(CycleButton.onOffBuilder(upnp)
                .withTooltip(v -> Tooltip.create(Component.literal(
                        "Ask your router for a UDP port forward using UPnP. Only talks to devices on your network. "
                                + "The forward is removed when you stop.")))
                .create(innerX, btnY2, innerWidth, 20, Component.literal("UPnP port forward"), (b, v) -> {
                    upnp = v;
                    save();
                }));

        addRenderableWidget(CycleButton.onOffBuilder(publicServices)
                .withTooltip(v -> Tooltip.create(Component.literal(
                        "If the router cannot help, ask public STUN servers (Cloudflare, Google) or a "
                                + "what-is-my-IP website for your public address. These services see your IP address.")))
                .create(innerX, btnY3, innerWidth, 20, Component.literal("Public STUN servers"), (b, v) -> {
                    publicServices = v;
                    save();
                }));
        y = cardBottom + 12;

        // Section: player cap
        addSectionTitle(x, y, "Player cap");
        y += 12;
        cardTop = y;
        int rowY = cardTop + CARD_PAD;
        cardBottom = rowY + 20 + CARD_PAD;
        addPanel(x, cardTop, right, cardBottom, PANEL_FILL, PANEL_BORDER);

        Button minus = Button.builder(Component.literal("-"), b -> {
                    P2PConfig.setMaxPlayers(P2PConfig.getMaxPlayers() - 1);
                    rebuildWidgets();
                })
                .bounds(innerX, rowY, 20, 20)
                .tooltip(Tooltip.create(Component.literal("Lower the player cap")))
                .build();
        minus.active = P2PConfig.getMaxPlayers() > P2PConfig.MIN_MAX_PLAYERS;
        addRenderableWidget(minus);

        Button plus = Button.builder(Component.literal("+"), b -> {
                    P2PConfig.setMaxPlayers(P2PConfig.getMaxPlayers() + 1);
                    rebuildWidgets();
                })
                .bounds(innerX + innerWidth - 20, rowY, 20, 20)
                .tooltip(Tooltip.create(Component.literal("Raise the player cap")))
                .build();
        plus.active = P2PConfig.getMaxPlayers() < P2PConfig.MAX_MAX_PLAYERS;
        addRenderableWidget(plus);

        int valueX0 = innerX + 22;
        int valueX1 = innerX + innerWidth - 22;
        addPanel(valueX0, rowY, valueX1, rowY + 20, INNER_FILL, PANEL_BORDER);
        foregroundOps.add(g -> g.centeredText(this.font,
                Component.literal("Max players: " + P2PConfig.getMaxPlayers()),
                (valueX0 + valueX1) / 2, rowY + 6, COLOR_TITLE));
        y = cardBottom + 12;

        // Note card
        List<FormattedCharSequence> noteLines = this.font.split(Component.literal(
                "Changes apply the next time you open to LAN or create a reply code. Settings are saved automatically. "
                        + "With everything off, friends can only reach you on the same network, over IPv6, "
                        + "or through the public IPv4 you type in yourself."), innerWidth);
        cardTop = y;
        cardBottom = cardTop + CARD_PAD + noteLines.size() * 10 + CARD_PAD - 2;
        addPanel(x, cardTop, right, cardBottom, PANEL_FILL, PANEL_BORDER);
        addWrappedText(innerX, cardTop + CARD_PAD, innerWidth, noteLines, COLOR_LABEL);

        addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, b -> onClose())
                .bounds(this.width / 2 - 100, this.height - FOOTER_HEIGHT + 7, 200, 20).build());
    }

    private void addSectionTitle(int x, int y, String title) {
        foregroundOps.add(g -> {
            g.fill(x, y + 1, x + 2, y + 8, COLOR_ACCENT);
            g.text(this.font, Component.literal(title), x + 6, y, COLOR_TITLE);
        });
    }

    private void addWrappedText(int x, int y, int width, List<FormattedCharSequence> lines, int color) {
        boolean centered = width >= 300;
        foregroundOps.add(g -> {
            for (int i = 0; i < lines.size(); i++) {
                if (centered) {
                    g.centeredText(this.font, lines.get(i), x + width / 2, y + i * 10, color);
                } else {
                    g.text(this.font, lines.get(i), x, y + i * 10, color);
                }
            }
        });
    }

    private void addPanel(int x0, int y0, int x1, int y1, int fill, int border) {
        panels.add(new Panel(x0, y0, x1, y1, fill, border));
    }

    private void save() {
        P2PConfig.setNat(pcp, upnp, publicServices);
    }

    @Override
    public void extractRenderState(@NonNull GuiGraphicsExtractor graphics) {
        Screen.extractListSeparators(graphics, 0, HEADER_HEIGHT, this.height - FOOTER_HEIGHT, this.width, 2, this.minecraft.level != null);
        for (Panel p : panels) {
            graphics.fill(p.x0(), p.y0(), p.x1(), p.y1(), p.fill());
            graphics.outline(p.x0(), p.y0(), p.x1() - p.x0(), p.y1() - p.y0(), p.border());
        }
        super.extractRenderState(graphics);
        graphics.centeredText(this.font, this.title, this.width / 2, (HEADER_HEIGHT - 9) / 2, COLOR_TITLE);
        for (Consumer<GuiGraphicsExtractor> op : foregroundOps) op.accept(graphics);
    }

    @Override
    public void onClose() {
        save();
        this.minecraft.setScreenAndShow(parent);
    }
}
