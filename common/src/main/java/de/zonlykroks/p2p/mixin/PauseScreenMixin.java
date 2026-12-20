package de.zonlykroks.p2p.mixin;

import de.zonlykroks.p2p.client.P2PScreen;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.layouts.GridLayout;
import net.minecraft.client.gui.layouts.LayoutElement;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** Adds a full-width P2P button row to the pause menu grid, just above Save and Quit. */
@Mixin(PauseScreen.class)
public abstract class PauseScreenMixin extends Screen {

    protected PauseScreenMixin(Component title) {
        super(title);
    }

    @Redirect(method = "createPauseMenu",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/client/gui/layouts/GridLayout$RowHelper;addChild(Lnet/minecraft/client/gui/layouts/LayoutElement;I)Lnet/minecraft/client/gui/layouts/LayoutElement;"))
    private LayoutElement p2p$insertButton(GridLayout.RowHelper rowHelper, LayoutElement element, int occupiedColumns) {
        Screen self = this;
        Button p2p = Button.builder(Component.literal("P2P Multiplayer"), b -> this.minecraft.setScreenAndShow(new P2PScreen(self)))
                .width(204)
                .tooltip(Tooltip.create(Component.literal("Host your world or join a friend over a direct peer-to-peer tunnel")))
                .build();
        rowHelper.addChild(p2p, 2);
        return rowHelper.addChild(element, occupiedColumns);
    }
}
