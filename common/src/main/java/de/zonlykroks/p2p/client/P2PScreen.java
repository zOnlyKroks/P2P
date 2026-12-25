package de.zonlykroks.p2p.client;

import de.zonlykroks.p2p.Codec;
import de.zonlykroks.p2p.P2PConfig;
import de.zonlykroks.p2p.P2PManager;
import de.zonlykroks.p2p.P2PManager.StatusKind;
import de.zonlykroks.p2p.host.TunnelHost;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.GuiPipeline;
import net.minecraft.client.gui.components.AbstractButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.components.WidgetSprites;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.InputWithModifiers;
import net.minecraft.client.sounds.SoundManager;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.util.FormattedCharSequence;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

public class P2PScreen extends Screen {

    private static final int TAB_HOST = 0;
    private static final int TAB_JOIN = 1;

    private static final int HEADER_HEIGHT = 24;
    private static final int FOOTER_HEIGHT = 33;
    private static final int MAX_CONTENT_WIDTH = 320;
    private static final int ROW_HEIGHT = 22;
    private static final int GAP = 4;
    private static final int CARD_PAD = 8;

    private static final int COLOR_TITLE = 0xFFFFFFFF;
    private static final int COLOR_LABEL = 0xFFA8A8A8;
    private static final int COLOR_DIM = 0xFF707070;
    private static final int COLOR_OK = 0xFF55FF55;
    private static final int COLOR_WARN = 0xFFFFD25A;
    private static final int COLOR_ERROR = 0xFFFF6B6B;
    private static final int COLOR_INFO = 0xFF80C0FF;
    private static final int COLOR_CODE = 0xFF7FE57F;
    private static final int COLOR_ACCENT = 0xFF65D96B;
    private static final int PANEL_FILL = 0xB0000000;
    private static final int PANEL_BORDER = 0x38FFFFFF;
    private static final int INNER_FILL = 0x90000000;
    private static final int ROW_ALT_FILL = 0x14FFFFFF;
    private static final int ROW_HOVER_FILL = 0x28FFFFFF;

    private static final Identifier INWORLD_HEADER_SEPARATOR = Identifier.withDefaultNamespace("textures/gui/inworld_header_separator.png");
    private static final Identifier INWORLD_FOOTER_SEPARATOR = Identifier.withDefaultNamespace("textures/gui/inworld_footer_separator.png");


    private final Screen parent;
    private int tab;

    // Shared status line (can be written from network threads)
    private volatile P2PManager.Status status;

    private int left;
    private int contentWidth;
    private int footerTop;
    private int statusY;
    private final List<TabButton> tabButtons = new ArrayList<>();
    private final List<Consumer<GuiGraphicsExtractor>> backgroundOps = new ArrayList<>();
    private final List<Consumer<GuiGraphicsExtractor>> foregroundOps = new ArrayList<>();

    private int page;
    private long lastHostSig = -1;
    private EditBox offerDisplay;
    private EditBox hostPublicBox;
    private EditBox replyBox;

    private long lastJoinSig = -1;
    private EditBox joinOfferBox;
    private EditBox guestPublicBox;

    private record ListRow(String name, String detail, int dotColor, boolean playerRow, String playerName, long guestId) {
    }

    public P2PScreen(Screen parent) {
        super(Component.translatable("p2p.title"));
        this.parent = parent;
        this.tab = (P2PManager.isSingleplayerWorld() || P2PManager.isHosting()) ? TAB_HOST : TAB_JOIN;
    }

    private static long computeHostSignature() {
        long sig = (P2PManager.isSingleplayerWorld() ? 1 : 0);
        sig = sig * 31 + (P2PManager.isLanPublished() ? 1 : 0);
        sig = sig * 31 + (P2PManager.isHosting() ? 1 : 0);
        String offer = P2PManager.offerCode();
        sig = sig * 31 + (offer == null ? 0 : offer.hashCode());
        for (P2PManager.OnlinePlayer p : P2PManager.onlinePlayers()) {
            sig = sig * 31 + p.name().hashCode();
        }
        for (TunnelHost.GuestInfo g : P2PManager.hostGuests()) {
            sig = sig * 31 + g.id();
            sig = sig * 31 + (g.connected() ? 1 : 0);
            sig = sig * 31 + g.connections();
            sig = sig * 31 + (g.remote() != null ? g.remote().hashCode() : 0);
        }
        return sig;
    }

    @Override
    protected void init() {
        backgroundOps.clear();
        foregroundOps.clear();
        tabButtons.clear();
        offerDisplay = null;
        hostPublicBox = null;
        replyBox = null;
        joinOfferBox = null;
        guestPublicBox = null;

        contentWidth = Math.min(MAX_CONTENT_WIDTH, this.width - 24);
        left = (this.width - contentWidth) / 2;
        footerTop = this.height - FOOTER_HEIGHT;
        statusY = footerTop - 14;

        int tabWidth = Math.min(140, (this.width - 24) / 2);
        int tabsX = (this.width - tabWidth * 2) / 2;
        tabButtons.add(addRenderableWidget(new TabButton(tabsX, 0, tabWidth, HEADER_HEIGHT, Component.translatable("p2p.tab.host"), TAB_HOST)));
        tabButtons.add(addRenderableWidget(new TabButton(tabsX + tabWidth, 0, tabWidth, HEADER_HEIGHT, Component.translatable("p2p.tab.join"), TAB_JOIN)));

        addRenderableWidget(Button.builder(Component.translatable("p2p.settings"), b -> this.minecraft.setScreenAndShow(new P2PConfigScreen(this)))
                .bounds(this.width / 2 - 100, footerTop + 7, 98, 20)
                .tooltip(Tooltip.create(Component.translatable("p2p.settings.tooltip")))
                .build());
        addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, b -> onClose())
                .bounds(this.width / 2 + 2, footerTop + 7, 98, 20).build());

        if (tab == TAB_HOST) {
            initHostTab();
        } else {
            initJoinTab();
        }
    }

    private void switchTab(int newTab) {
        if (this.tab == newTab) return;
        this.tab = newTab;
        this.page = 0;
        this.status = null;
        rebuildWidgets();
    }

    private void setStatus(StatusKind kind, String key, Object... args) {
        this.status = new P2PManager.Status(Component.translatable(key, args), kind);
    }

    private int right() {
        return left + contentWidth;
    }

    private void addCard(int x0, int y0, int x1, int y1) {
        backgroundOps.add(g -> panel(g, x0, y0, x1, y1));
    }

    private void addInnerPanel(int x0, int y0, int x1, int y1) {
        backgroundOps.add(g -> {
            g.fill(x0, y0, x1, y1, INNER_FILL);
            g.outline(x0, y0, x1 - x0, y1 - y0, PANEL_BORDER);
        });
    }

    private int addSectionTitle(int x, int y, Component title) {
        foregroundOps.add(g -> {
            g.fill(x, y + 1, x + 2, y + 8, COLOR_ACCENT);
            g.text(this.font, title, x + 6, y, COLOR_TITLE);
        });
        return 6 + this.font.width(title);
    }

    private void addFieldLabel(int x, int y, Component label, Component hint) {
        foregroundOps.add(g -> {
            g.text(this.font, label, x, y, COLOR_LABEL);
            if (hint != null) {
                g.text(this.font, hint, x + this.font.width(label) + 5, y, COLOR_DIM);
            }
        });
    }

    /** Returns the y below the text. */
    private int addCenteredIntro(int y, Component heading, Component description) {
        final int headingY = y;
        foregroundOps.add(g -> g.centeredText(this.font, heading, this.width / 2, headingY, COLOR_TITLE));
        y += 14;
        List<FormattedCharSequence> lines = this.font.split(description, contentWidth);
        final int descY = y;
        foregroundOps.add(g -> {
            for (int i = 0; i < lines.size(); i++) {
                g.centeredText(this.font, lines.get(i), this.width / 2, descY + i * 10, COLOR_LABEL);
            }
        });
        return y + lines.size() * 10;
    }

    private void addMaxPlayersControls(int x, int y, int width) {
        Button minus = Button.builder(Component.literal("-"), b -> adjustMaxPlayers(-1))
                .bounds(x, y, 20, 20)
                .tooltip(Tooltip.create(Component.translatable("p2p.max_players.lower")))
                .build();
        minus.active = P2PManager.maxPlayers() > P2PConfig.MIN_MAX_PLAYERS;
        addRenderableWidget(minus);

        Button plus = Button.builder(Component.literal("+"), b -> adjustMaxPlayers(+1))
                .bounds(x + width - 20, y, 20, 20)
                .tooltip(Tooltip.create(Component.translatable("p2p.max_players.raise")))
                .build();
        plus.active = P2PManager.maxPlayers() < P2PConfig.MAX_MAX_PLAYERS;
        addRenderableWidget(plus);

        int innerX0 = x + 22;
        int innerX1 = x + width - 22;
        addInnerPanel(innerX0, y, innerX1, y + 20);
        foregroundOps.add(g -> g.centeredText(this.font,
                Component.translatable("p2p.max_players", P2PManager.maxPlayers()), (innerX0 + innerX1) / 2, y + 6, COLOR_TITLE));
    }

    private void initHostTab() {
        boolean inWorld = P2PManager.isSingleplayerWorld();
        boolean hosting = P2PManager.isHosting();
        boolean published = P2PManager.isLanPublished();
        int cx = this.width / 2;
        int y = HEADER_HEIGHT + 16;

        if (!inWorld) {
            y = addCenteredIntro(y, Component.translatable("p2p.host.no_world"), Component.translatable("p2p.host.no_world.desc"));
            y += 14;
            int cardWidth = Math.min(260, contentWidth);
            int cardX = cx - cardWidth / 2;
            int innerX = cardX + 10;
            int innerWidth = cardWidth - 20;
            int buttonWidth = Math.min(200, innerWidth);
            int cardTop = y;
            int cardBottom = cardTop + 10 + 20 + 8 + 20 + 10;
            addCard(cardX, cardTop, cardX + cardWidth, cardBottom);
            addRenderableWidget(Button.builder(Component.translatable("p2p.host.join_instead"), b -> switchTab(TAB_JOIN))
                    .bounds(cx - buttonWidth / 2, cardTop + 10, buttonWidth, 20).build());
            int mpWidth = Math.min(160, innerWidth);
            addMaxPlayersControls(cx - mpWidth / 2, cardTop + 38, mpWidth);
            lastHostSig = computeHostSignature();
            return;
        }

        if (!published || !hosting) {
            y = addCenteredIntro(y, Component.translatable("p2p.host.closed"), Component.translatable("p2p.host.closed.desc"));
            y += 14;
            int cardWidth = Math.min(260, contentWidth);
            int cardX = cx - cardWidth / 2;
            int innerWidth = cardWidth - 20;
            int buttonWidth = Math.min(200, innerWidth);
            int cardTop = y;
            int cardBottom = cardTop + 10 + 20 + 8 + 20 + 10;
            addCard(cardX, cardTop, cardX + cardWidth, cardBottom);
            addRenderableWidget(Button.builder(Component.translatable("p2p.host.open"), b -> openLan())
                    .bounds(cx - buttonWidth / 2, cardTop + 10, buttonWidth, 20)
                    .tooltip(Tooltip.create(Component.translatable("p2p.host.open.tooltip")))
                    .build());
            int mpWidth = Math.min(160, innerWidth);
            addMaxPlayersControls(cx - mpWidth / 2, cardTop + 38, mpWidth);
            lastHostSig = computeHostSignature();
            return;
        }

        initHostingLayout();
        lastHostSig = computeHostSignature();
    }

    private void initHostingLayout() {
        int buttonWidth = 80;
        int innerX = left + CARD_PAD;
        int innerRight = right() - CARD_PAD;
        int innerWidth = contentWidth - CARD_PAD * 2;
        int fieldWidth = innerWidth - buttonWidth - GAP;
        int buttonX = innerRight - buttonWidth;
        int y = HEADER_HEIGHT + 10;

        final int cardTop = y;
        final int cardHeight = 7 + 12 + 3 * (10 + 20) + 2 * 5 + 7;
        final int cardBottom = cardTop + cardHeight;
        addCard(left, cardTop, right(), cardBottom);

        final int headerY = cardTop + 7;
        final int headerTextEnd = innerX + addSectionTitle(innerX, headerY, Component.translatable("p2p.host.invite"));
        foregroundOps.add(g -> {
            String hs = P2PManager.hostStatus().getString();
            int max = innerRight - headerTextEnd - 12;
            String shown = ellipsize(this.font, hs, max);
            int color = switch (P2PManager.hostNatState()) {
                case FOUND -> COLOR_OK;
                case SEARCHING -> COLOR_WARN;
                case NONE -> COLOR_LABEL;
            };
            int dotColor = switch (P2PManager.hostNatState()) {
                case FOUND -> COLOR_OK;
                case SEARCHING -> blink() ? COLOR_WARN : 0xFF806A30;
                case NONE -> COLOR_DIM;
            };
            int textX = innerRight - this.font.width(shown);
            g.fill(textX - 7, headerY + 2, textX - 3, headerY + 6, dotColor);
            g.text(this.font, Component.literal(shown), textX, headerY, color);
            if (this.font.width(hs) > max && g.mouseX() >= textX && g.mouseX() < innerRight
                    && g.mouseY() >= headerY - 1 && g.mouseY() < headerY + 9) {
                g.setTooltipForNextFrame(this.font, Component.literal(hs), g.mouseX(), g.mouseY());
            }
        });

        int fieldY = cardTop + 20;

        addFieldLabel(innerX, fieldY, Component.translatable("p2p.host.offer"), Component.translatable("p2p.host.offer.hint"));
        int offerY = fieldY + 10;
        String offer = P2PManager.offerCode() == null ? "" : P2PManager.offerCode();
        offerDisplay = new EditBox(this.font, innerX, offerY, fieldWidth, 20, Component.translatable("p2p.host.offer"));
        offerDisplay.setMaxLength(2000);
        offerDisplay.setValue(offer);
        offerDisplay.setEditable(false);
        offerDisplay.setTextColorUneditable(COLOR_CODE);
        offerDisplay.moveCursorToStart(false);
        offerDisplay.setTooltip(Tooltip.create(Component.translatable("p2p.host.offer.tooltip")));
        addRenderableWidget(offerDisplay);
        addRenderableWidget(Button.builder(Component.translatable("p2p.host.offer.copy"), b -> copyOffer())
                .bounds(buttonX, offerY, buttonWidth, 20)
                .tooltip(Tooltip.create(Component.translatable("p2p.host.offer.copy.tooltip")))
                .build());

        fieldY += 10 + 20 + 5;
        addFieldLabel(innerX, fieldY, Component.translatable("p2p.host.reply"), Component.translatable("p2p.host.reply.hint"));
        int replyY = fieldY + 10;
        replyBox = new EditBox(this.font, innerX, replyY, fieldWidth, 20, Component.translatable("p2p.host.reply"));
        replyBox.setMaxLength(2000);
        replyBox.setHint(Component.translatable("p2p.host.reply.placeholder"));
        addRenderableWidget(replyBox);
        addRenderableWidget(Button.builder(Component.translatable("p2p.host.reply.add"), b -> acceptReply())
                .bounds(buttonX, replyY, buttonWidth, 20)
                .tooltip(Tooltip.create(Component.translatable("p2p.host.reply.add.tooltip")))
                .build());

        fieldY += 10 + 20 + 5;
        addFieldLabel(innerX, fieldY, Component.translatable("p2p.host.public_ip"), Component.translatable("p2p.host.public_ip.hint"));
        int publicY = fieldY + 10;
        hostPublicBox = new EditBox(this.font, innerX, publicY, fieldWidth, 20, Component.translatable("p2p.public_ip"));
        hostPublicBox.setMaxLength(64);
        hostPublicBox.setHint(Component.translatable("p2p.public_ip.example", "203.0.113.7"));
        hostPublicBox.setValue(P2PManager.hostPublicIpText());
        hostPublicBox.setTooltip(Tooltip.create(Component.translatable("p2p.host.public_ip.tooltip")));
        addRenderableWidget(hostPublicBox);
        addRenderableWidget(Button.builder(Component.translatable("p2p.host.public_ip.set"), b -> applyHostPublicIp())
                .bounds(buttonX, publicY, buttonWidth, 20)
                .tooltip(Tooltip.create(Component.translatable("p2p.host.public_ip.set.tooltip")))
                .build());

        y = cardBottom + 10;

        addRenderableWidget(Button.builder(Component.translatable("p2p.host.close"), b -> closeLan())
                .bounds(left, y, 92, 20)
                .tooltip(Tooltip.create(Component.translatable("p2p.host.close.tooltip")))
                .build());
        addMaxPlayersControls(right() - 150, y, 150);
        y += ROW_HEIGHT + 8;

        List<ListRow> rows = buildRows();
        int listHeaderY = y;
        int panelTop = listHeaderY + 14;
        int panelBottom = Math.max(panelTop + ROW_HEIGHT + 4, statusY - 6);
        int rowsPerPage = Math.max(1, (panelBottom - panelTop - 4) / ROW_HEIGHT);
        int pages = Math.max(1, (rows.size() + rowsPerPage - 1) / rowsPerPage);
        page = Math.clamp(page, 0, pages - 1);

        int connected = 0;
        for (TunnelHost.GuestInfo g : P2PManager.hostGuests()) if (g.connected()) connected++;
        int titleEnd = left + addSectionTitle(left, listHeaderY, Component.translatable("p2p.host.list")) + 10;
        String counts = Component.translatable("p2p.host.list.counts", P2PManager.onlinePlayers().size(), connected).getString();
        int pagerWidth = pages > 1 ? 18 + 4 + 34 + 4 + 18 : 0;
        int countsMax = right() - pagerWidth - 6 - titleEnd;
        String shownCounts = ellipsize(this.font, counts, countsMax);
        foregroundOps.add(g -> g.text(this.font, Component.literal(shownCounts), titleEnd, listHeaderY, COLOR_DIM));

        if (pages > 1) {
            int pagerX = right() - pagerWidth;
            Button prev = Button.builder(Component.literal("<"), b -> {
                page--;
                rebuildWidgets();
            }).bounds(pagerX, listHeaderY - 4, 18, 16).tooltip(Tooltip.create(Component.translatable("p2p.page.previous"))).build();
            prev.active = page > 0;
            addRenderableWidget(prev);
            Button next = Button.builder(Component.literal(">"), b -> {
                page++;
                rebuildWidgets();
            }).bounds(right() - 18, listHeaderY - 4, 18, 16).tooltip(Tooltip.create(Component.translatable("p2p.page.next"))).build();
            next.active = page < pages - 1;
            addRenderableWidget(next);
            String pageText = (page + 1) + " / " + pages;
            foregroundOps.add(g -> g.centeredText(this.font, Component.literal(pageText), pagerX + 18 + 4 + 17, listHeaderY + 1, COLOR_LABEL));
        }

        addCard(left, panelTop, right(), panelBottom);

        if (rows.isEmpty()) {
            int midY = (panelTop + panelBottom) / 2;
            foregroundOps.add(g -> {
                g.centeredText(this.font, Component.translatable("p2p.host.list.empty"), this.width / 2, midY - 6, COLOR_LABEL);
                if (panelBottom - panelTop >= 34) {
                    g.centeredText(this.font, Component.translatable("p2p.host.list.empty.desc"),
                            this.width / 2, midY + 6, COLOR_DIM);
                }
            });
            return;
        }

        int from = page * rowsPerPage;
        int to = Math.min(rows.size(), from + rowsPerPage);
        for (int i = from; i < to; i++) {
            ListRow row = rows.get(i);
            int rowTop = panelTop + 2 + (i - from) * ROW_HEIGHT;
            int x0 = left + 2;
            int x1 = right() - 2;
            boolean alt = ((i - from) & 1) == 1;
            int actionWidth = 54;
            Button action = Button.builder(Component.translatable(row.playerRow() ? "p2p.host.list.kick" : "p2p.host.list.remove"), b -> actOnRow(row))
                    .bounds(x1 - actionWidth - 2, rowTop + 3, actionWidth, 16)
                    .tooltip(Tooltip.create(row.playerRow()
                            ? Component.translatable("p2p.host.list.kick.tooltip", row.playerName())
                            : Component.translatable("p2p.host.list.remove.tooltip")))
                    .build();
            addRenderableWidget(action);

            backgroundOps.add(g -> {
                boolean hovered = g.mouseX() >= x0 && g.mouseX() < x1 && g.mouseY() >= rowTop && g.mouseY() < rowTop + ROW_HEIGHT;
                if (hovered) {
                    g.fill(x0, rowTop, x1, rowTop + ROW_HEIGHT, ROW_HOVER_FILL);
                } else if (alt) {
                    g.fill(x0, rowTop, x1, rowTop + ROW_HEIGHT, ROW_ALT_FILL);
                }
            });
            foregroundOps.add(g -> {
                int dotX = x0 + 7;
                int dotY = rowTop + 9;
                g.fill(dotX, dotY, dotX + 4, dotY + 4, row.dotColor());
                int textX = dotX + 10;
                int textY = rowTop + 7;
                int maxText = action.getX() - 6 - textX;
                String name = ellipsize(this.font, row.name(), maxText);
                g.text(this.font, Component.literal(name), textX, textY, COLOR_TITLE);
                int detailX = textX + this.font.width(name) + 6;
                int detailMax = action.getX() - 6 - detailX;
                if (detailMax > 12 && !row.detail().isEmpty()) {
                    g.text(this.font, Component.literal(ellipsize(this.font, row.detail(), detailMax)), detailX, textY, COLOR_LABEL);
                }
            });
        }
    }

    /** Connected Minecraft players first, then P2P friends/tunnels. */
    private static List<ListRow> buildRows() {
        List<ListRow> rows = new ArrayList<>();
        for (P2PManager.OnlinePlayer player : P2PManager.onlinePlayers()) {
            rows.add(new ListRow(player.name(), Component.translatable("p2p.host.list.in_game").getString(), COLOR_OK, true, player.name(), 0));
        }
        for (TunnelHost.GuestInfo guest : P2PManager.hostGuests()) {
            Component detail;
            int color;
            if (guest.connected()) {
                String addr = guest.remote() != null ? Codec.formatAddress(guest.remote()) : "?";
                detail = Component.translatable("p2p.host.list.tunnel_up", addr);
                color = COLOR_OK;
            } else {
                detail = Component.translatable("p2p.host.list.waiting");
                color = COLOR_WARN;
            }
            String name = guest.name().isEmpty()
                    ? Component.translatable("p2p.host.list.unnamed", guest.index()).getString()
                    : guest.name();
            rows.add(new ListRow(name, detail.getString(), color, false, null, guest.id()));
        }
        return rows;
    }

    private void actOnRow(ListRow row) {
        if (row.playerRow()) {
            boolean ok = P2PManager.kickPlayer(row.playerName());
            setStatus(ok ? StatusKind.OK : StatusKind.ERROR,
                    ok ? "p2p.host.kicked" : "p2p.host.kick_failed", row.playerName());
        } else {
            boolean ok = P2PManager.removeGuest(row.guestId());
            setStatus(ok ? StatusKind.OK : StatusKind.INFO, ok ? "p2p.host.removed" : "p2p.host.already_removed", row.name());
        }
        rebuildWidgets();
    }

    private void openLan() {
        boolean ok = P2PManager.openLan();
        setStatus(ok ? StatusKind.OK : StatusKind.ERROR, ok ? "p2p.host.opened" : "p2p.host.open_failed");
        rebuildWidgets();
    }

    private void closeLan() {
        boolean ok = P2PManager.closeLan();
        setStatus(StatusKind.INFO, ok ? "p2p.host.closed_lan" : "p2p.host.already_closed");
        rebuildWidgets();
    }

    private void copyOffer() {
        String code = P2PManager.offerCode();
        if (code != null) {
            this.minecraft.keyboardHandler.setClipboard(code);
            if (offerDisplay != null) {
                offerDisplay.setValue(code);
                offerDisplay.moveCursorToStart(false);
            }
            setStatus(StatusKind.OK, "p2p.host.offer.copied");
        }
    }

    private void adjustMaxPlayers(int delta) {
        P2PManager.setMaxPlayers(P2PManager.maxPlayers() + delta);
        setStatus(StatusKind.INFO, "p2p.max_players.set", P2PManager.maxPlayers());
        rebuildWidgets();
    }

    private void applyHostPublicIp() {
        String raw = hostPublicBox == null ? "" : hostPublicBox.getValue();
        if (P2PManager.updateHostPublicIp(raw)) {
            setStatus(StatusKind.OK, raw.isBlank() ? "p2p.host.public_ip.cleared" : "p2p.host.public_ip.added");
            rebuildWidgets();
        } else {
            setStatus(StatusKind.ERROR, "p2p.join.invalid_ip");
        }
    }

    private void acceptReply() {
        Component error = P2PManager.acceptGuestReply(replyBox == null ? "" : replyBox.getValue());
        if (error == null) {
            setStatus(StatusKind.OK, "p2p.host.reply.added");
            if (replyBox != null) replyBox.setValue("");
            rebuildWidgets();
        } else {
            this.status = new P2PManager.Status(error, StatusKind.ERROR);
        }
    }

    private void initJoinTab() {
        String reply = P2PManager.replyCode();
        int cx = this.width / 2;
        int y = HEADER_HEIGHT + 14;
        lastJoinSig = computeJoinSignature();

        if (reply == null && P2PManager.isPreparingReply()) {
            initPreparingLayout(cx, y);
            return;
        }

        if (reply != null) {
            initReplyLayout(cx, y, reply);
            return;
        }

        y = addCenteredIntro(y, Component.translatable("p2p.join.title"), Component.translatable("p2p.join.desc"));
        y += 14;

        final int cardTop = y;
        final int pad = 10;
        final int innerX = left + pad;
        final int innerWidth = contentWidth - pad * 2;

        int label1Y = cardTop + pad;
        int offerBoxY = label1Y + 10;
        int label2Y = offerBoxY + 20 + 8;
        int publicBoxY = label2Y + 10;
        int buttonY = publicBoxY + 20 + 12;
        int buttonWidth = Math.min(200, innerWidth);
        int cardBottom = buttonY + 20 + pad;
        addCard(left, cardTop, right(), cardBottom);

        addFieldLabel(innerX, label1Y, Component.translatable("p2p.join.offer"), null);
        joinOfferBox = new EditBox(this.font, innerX, offerBoxY, innerWidth, 20, Component.translatable("p2p.join.offer"));
        joinOfferBox.setMaxLength(2000);
        joinOfferBox.setHint(Component.translatable("p2p.join.offer.placeholder"));
        addRenderableWidget(joinOfferBox);

        addFieldLabel(innerX, label2Y, Component.translatable("p2p.public_ip"), Component.translatable("p2p.public_ip.optional"));
        guestPublicBox = new EditBox(this.font, innerX, publicBoxY, innerWidth, 20, Component.translatable("p2p.public_ip"));
        guestPublicBox.setMaxLength(64);
        guestPublicBox.setHint(Component.translatable("p2p.public_ip.example", "203.0.113.7"));
        guestPublicBox.setTooltip(Tooltip.create(Component.translatable("p2p.join.public_ip.tooltip")));
        addRenderableWidget(guestPublicBox);

        addRenderableWidget(Button.builder(Component.translatable("p2p.join.create"), b -> createReply())
                .bounds(cx - buttonWidth / 2, buttonY, buttonWidth, 20)
                .tooltip(Tooltip.create(Component.translatable("p2p.join.create.tooltip")))
                .build());

        setInitialFocus(joinOfferBox);
    }

    private void initPreparingLayout(int cx, int y) {
        y = addCenteredIntro(y, Component.translatable("p2p.join.preparing"), Component.translatable("p2p.join.preparing.desc"));
        y += 14;

        int cardWidth = Math.min(260, contentWidth);
        int cardX = cx - cardWidth / 2;
        int pad = 12;
        int barX = cardX + pad;
        int barW = cardWidth - pad * 2;
        int cardTop = y;
        int barY = cardTop + 14;
        int textY = barY + 14;
        int buttonY = textY + 16;
        int cardBottom = buttonY + 20 + 12;
        addCard(cardX, cardTop, cardX + cardWidth, cardBottom);

        foregroundOps.add(g -> {
            g.fill(barX, barY, barX + barW, barY + 4, 0x70000000);
            g.outline(barX - 1, barY - 1, barW + 2, 6, PANEL_BORDER);
            float phase = (System.currentTimeMillis() % 1400) / 1400.0F;
            int segment = Math.max(28, barW / 3);
            int travel = barW - segment;
            int pos = (int) (travel * (1.0F - Math.abs(2.0F * phase - 1.0F)));
            g.fill(barX + pos, barY, barX + pos + segment, barY + 4, COLOR_ACCENT);
            int dots = (int) ((System.currentTimeMillis() / 300) % 4);
            g.centeredText(this.font, Component.translatable("p2p.join.please_wait").append(".".repeat(dots)), cx, textY, COLOR_INFO);
        });

        addRenderableWidget(Button.builder(CommonComponents.GUI_CANCEL, b -> {
            P2PManager.disconnectGuest();
            setStatus(StatusKind.INFO, "p2p.join.cancelled");
            rebuildWidgets();
        }).bounds(cx - 60, buttonY, 120, 20).build());
    }

    private void initReplyLayout(int cx, int y, String reply) {
        y = addCenteredIntro(y, Component.translatable("p2p.join.reply"), Component.translatable("p2p.join.reply.desc"));
        y += 10;

        int pad = 8;
        List<String> lines = wrapByWidth(this.font, reply, contentWidth - pad * 2);
        int reservedBelow = 8 + 20 + 8 + 24;
        int maxLines = Math.clamp((statusY - 6 - y - reservedBelow - pad * 2) / 10, 2, 8);
        boolean truncated = lines.size() > maxLines;
        List<String> shown = truncated ? new ArrayList<>(lines.subList(0, maxLines)) : lines;
        if (truncated) {
            String last = shown.get(maxLines - 1);
            shown.set(maxLines - 1, ellipsize(this.font, last + "...", contentWidth - pad * 2));
        }
        int panelTop = y;
        int panelBottom = panelTop + shown.size() * 10 + pad * 2 - 1;
        addCard(left, panelTop, right(), panelBottom);
        foregroundOps.add(g -> {
            for (int i = 0; i < shown.size(); i++) {
                g.text(this.font, Component.literal(shown.get(i)), left + pad, panelTop + pad + i * 10, COLOR_CODE, false);
            }
        });
        y = panelBottom + 8;

        int half = (contentWidth - GAP) / 2;
        addRenderableWidget(Button.builder(Component.translatable("p2p.join.reply.copy"), b -> copyReply())
                .bounds(left, y, half, 20)
                .tooltip(Tooltip.create(Component.translatable("p2p.join.reply.copy.tooltip")))
                .build());
        addRenderableWidget(Button.builder(CommonComponents.GUI_CANCEL, b -> {
            P2PManager.disconnectGuest();
            setStatus(StatusKind.INFO, "p2p.join.cancelled");
            rebuildWidgets();
        }).bounds(right() - half, y, half, 20)
                .tooltip(Tooltip.create(Component.translatable("p2p.join.reply.cancel.tooltip")))
                .build());
        y += 20 + 8;

        final int statusPanelY = y;
        foregroundOps.add(g -> {
            P2PManager.Status guest = P2PManager.guestStatus();
            if (guest == null) return;
            String shownStatus = ellipsize(this.font, guest.text().getString(), contentWidth - 34);
            StatusKind kind = guest.kind();
            int textColor = switch (kind) {
                case OK -> COLOR_OK;
                case ERROR -> COLOR_ERROR;
                case INFO -> COLOR_INFO;
            };
            int dotColor = switch (kind) {
                case OK -> COLOR_OK;
                case ERROR -> COLOR_ERROR;
                case INFO -> blink() ? COLOR_INFO : 0xFF4060A0;
            };
            int borderColor = (textColor & 0x00FFFFFF) | 0x50000000;
            g.fill(left, statusPanelY, right(), statusPanelY + 24, 0x90000000);
            g.outline(left, statusPanelY, contentWidth, 24, borderColor);
            int textWidth = this.font.width(shownStatus);
            int startX = cx - (10 + textWidth) / 2;
            g.fill(startX, statusPanelY + 10, startX + 4, statusPanelY + 14, dotColor);
            g.text(this.font, Component.literal(shownStatus), startX + 10, statusPanelY + 8, textColor);
        });
    }

    private void copyReply() {
        String code = P2PManager.replyCode();
        if (code != null) {
            this.minecraft.keyboardHandler.setClipboard(code);
            setStatus(StatusKind.OK, "p2p.join.reply.copied");
        }
    }

    private void createReply() {
        boolean started = P2PManager.createReply(joinOfferBox == null ? "" : joinOfferBox.getValue(),
                guestPublicBox == null ? "" : guestPublicBox.getValue(), this, s -> this.status = s);
        if (started) {
            this.status = null;
            rebuildWidgets();
        }
    }


    private static long computeJoinSignature() {
        String reply = P2PManager.replyCode();
        return (reply == null ? 0 : reply.hashCode()) * 31L + (P2PManager.isPreparingReply() ? 1 : 0);
    }

    @Override
    public void tick() {
        super.tick();
        if (tab == TAB_HOST) {
            long sig = computeHostSignature();
            if (sig != lastHostSig) {
                lastHostSig = sig;
                rebuildWidgets();
            }
        } else {
            long sig = computeJoinSignature();
            if (sig != lastJoinSig) {
                lastJoinSig = sig;
                rebuildWidgets();
            }
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics) {
        extractSeparators(graphics);
        for (Consumer<GuiGraphicsExtractor> op : backgroundOps) op.accept(graphics);
        super.extractRenderState(graphics);
        for (Consumer<GuiGraphicsExtractor> op : foregroundOps) op.accept(graphics);
        extractStatus(graphics);
    }

    private void extractSeparators(GuiGraphicsExtractor graphics) {
        boolean inWorld = this.minecraft.level != null;
        Identifier header = inWorld ? INWORLD_HEADER_SEPARATOR : Screen.HEADER_SEPARATOR;
        Identifier footer = inWorld ? INWORLD_FOOTER_SEPARATOR : Screen.FOOTER_SEPARATOR;
        int tabsLeft = tabButtons.isEmpty() ? this.width : tabButtons.getFirst().getX();
        int tabsRight = tabButtons.isEmpty() ? this.width : tabButtons.getLast().getRight();
        int sepY = HEADER_HEIGHT - 2;
        graphics.blit(GuiPipeline.TEXTURED, header, 0, sepY, 0.0F, 0.0F, tabsLeft, 2, 32, 2);
        graphics.blit(GuiPipeline.TEXTURED, header, tabsRight, sepY, 0.0F, 0.0F, this.width - tabsRight, 2, 32, 2);
        graphics.blit(GuiPipeline.TEXTURED, footer, 0, footerTop, 0.0F, 0.0F, this.width, 2, 32, 2);
    }

    private void extractStatus(GuiGraphicsExtractor graphics) {
        P2PManager.Status current = this.status;
        if (current == null) return;
        int color = switch (current.kind()) {
            case OK -> COLOR_OK;
            case ERROR -> COLOR_ERROR;
            case INFO -> COLOR_WARN;
        };
        String shown = ellipsize(this.font, current.text().getString(), this.width - 60);
        int w = this.font.width(shown);
        int cx = this.width / 2;
        int x0 = cx - (w + 18) / 2;
        int x1 = x0 + w + 18;
        int y0 = statusY - 3;
        int y1 = statusY + 12;
        graphics.fill(x0, y0, x1, y1, 0xA0000000);
        graphics.outline(x0, y0, x1 - x0, y1 - y0, (color & 0x00FFFFFF) | 0x50000000);
        graphics.fill(x0 + 5, statusY + 1, x0 + 9, statusY + 5, color);
        graphics.text(this.font, Component.literal(shown), x0 + 13, statusY, color);
    }

    private static void panel(GuiGraphicsExtractor graphics, int x0, int y0, int x1, int y1) {
        graphics.fill(x0, y0, x1, y1, PANEL_FILL);
        graphics.outline(x0, y0, x1 - x0, y1 - y0, PANEL_BORDER);
    }

    private static boolean blink() {
        return (System.currentTimeMillis() / 500) % 2 == 0;
    }

    private static String ellipsize(Font font, String text, int maxWidth) {
        if (text == null) return "";
        if (maxWidth <= 0) return "";
        if (font.width(text) <= maxWidth) return text;
        String ellipsis = "...";
        return font.plainSubstrByWidth(text, Math.max(0, maxWidth - font.width(ellipsis))) + ellipsis;
    }

    private static List<String> wrapByWidth(Font font, String text, int maxWidth) {
        List<String> lines = new ArrayList<>();
        if (text == null || text.isEmpty()) return lines;
        String rest = text;
        while (!rest.isEmpty()) {
            String line = font.plainSubstrByWidth(rest, maxWidth);
            if (line.isEmpty()) line = rest.substring(0, 1);
            lines.add(line);
            rest = rest.substring(line.length());
        }
        return lines;
    }

    @Override
    public void onClose() {
        this.minecraft.setScreenAndShow(parent);
    }

    /** Uses the tab sprites from the Create World screen. */
    private final class TabButton extends AbstractButton {
        private static final WidgetSprites SPRITES = new WidgetSprites(
                Identifier.withDefaultNamespace("widget/tab_selected"),
                Identifier.withDefaultNamespace("widget/tab"),
                Identifier.withDefaultNamespace("widget/tab_selected_highlighted"),
                Identifier.withDefaultNamespace("widget/tab_highlighted")
        );

        private final int targetTab;

        TabButton(int x, int y, int width, int height, Component label, int targetTab) {
            super(x, y, width, height, label);
            this.targetTab = targetTab;
        }

        private boolean isSelected() {
            return tab == targetTab;
        }

        @Override
        public void onPress(InputWithModifiers input) {
            switchTab(targetTab);
        }

        @Override
        protected void extractContents(GuiGraphicsExtractor graphics) {
            boolean selected = isSelected();
            graphics.blitSprite(GuiPipeline.TEXTURED, SPRITES.get(selected, this.isHighlighted()),
                    this.getX(), this.getY(), this.width, this.height);
            Font font = Minecraft.getInstance().font;
            if (selected) {
                int w = Math.min(font.width(this.getMessage()), this.getWidth() - 4);
                int x = this.getX() + (this.getWidth() - w) / 2;
                int y = this.getY() + this.getHeight() - 2;
                graphics.fill(x, y, x + w, y + 1, 0xFFFFFFFF);
            }
            int top = this.getY() + (selected ? 0 : 3);
            graphics.textRendererForWidget(this, GuiGraphicsExtractor.HoveredTextEffects.NONE)
                    .acceptScrollingWithDefaultCenter(this.getMessage(), this.getX() + 1, this.getRight() - 1, top, this.getBottom());
        }

        @Override
        public void playDownSound(SoundManager soundManager) {
            if (!isSelected()) super.playDownSound(soundManager);
        }

        @Override
        protected void updateWidgetNarration(NarrationElementOutput output) {
            this.defaultButtonNarrationText(output);
        }
    }
}
