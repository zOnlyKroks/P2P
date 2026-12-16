package de.zonlykroks.p2p.client;

import de.zonlykroks.p2p.P2PManager;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * Simple screen to see the current hosting invite code and join a friend's room.
 */
public class P2PScreen extends Screen {

    private final Screen parent;
    private EditBox inviteBox;
    private volatile String status = "";

    public P2PScreen(Screen parent) {
        super(Component.literal("P2P Multiplayer"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        int cx = this.width / 2;

        inviteBox = new EditBox(this.font, cx - 160, 86, 320, 20, Component.literal("Invite code"));
        inviteBox.setMaxLength(200);
        inviteBox.setHint(Component.literal("P2P1-ROOM-TOKEN@rendezvous:port"));
        String currentInvite = P2PManager.inviteCode();
        if (currentInvite == null) currentInvite = "";
        inviteBox.setValue(currentInvite);
        addRenderableWidget(inviteBox);

        addRenderableWidget(Button.builder(Component.literal("Join"), b -> attemptJoin())
                .bounds(cx - 160, 114, 155, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Back"), b -> onClose())
                .bounds(cx + 5, 114, 155, 20).build());

        if (P2PManager.isHosting()) {
            addRenderableWidget(Button.builder(Component.literal("Stop hosting"), b -> {
                P2PManager.stopHosting();
                this.status = "Stopped hosting.";
            }).bounds(cx - 80, 142, 160, 20).build());
        }
    }

    private void attemptJoin() {
        String raw = inviteBox.getValue();
        status = "Parsing invite code...";
        P2PManager.join(raw, this, msg -> this.status = msg);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics) {
        super.extractRenderState(graphics);
        int cx = this.width / 2;
        graphics.centeredText(this.font, this.title, cx, 18, 0xFFFFFFFF);
        graphics.centeredText(this.font, Component.literal(P2PManager.hostStatus()), cx, 42, 0xFFA0A0A0);

        String invite = P2PManager.inviteCode();
        if (invite != null) {
            graphics.centeredText(this.font, Component.literal("Invite code (share with a friend):"), cx, 58, 0xFFA0A0A0);
            graphics.centeredText(this.font, Component.literal(invite), cx, 69, 0xFF55FF55);
        }

        String currentStatus = this.status;
        if (currentStatus != null && !currentStatus.isEmpty()) {
            graphics.centeredText(this.font, Component.literal(currentStatus), cx, 178, 0xFFFFFF80);
        }
        String guest = P2PManager.guestStatus();
        if (guest != null && !guest.isEmpty()) {
            graphics.centeredText(this.font, Component.literal(guest), cx, 192, 0xFF80C0FF);
        }
        graphics.centeredText(this.font, Component.literal("Run the rendezvous server (gradlew :core:rendezvous) and set -Dp2p.rendezvous=host:port for remote play."),
                cx, this.height - 20, 0xFF808080);
    }

    @Override
    public void onClose() {
        this.minecraft.setScreenAndShow(parent);
    }
}
