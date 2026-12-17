package de.zonlykroks.p2p.mixin;

import de.zonlykroks.p2p.client.P2PScreen;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Adds an in-world P2P button to the pause menu. */
@Mixin(PauseScreen.class)
public abstract class PauseScreenMixin extends Screen {

    protected PauseScreenMixin(Component title) {
        super(title);
    }

    @Inject(method = "init()V", at = @At("TAIL"))
    private void p2p$addButton(CallbackInfo ci) {
        Screen self = this;
        this.addRenderableWidget(Button.builder(Component.literal("P2P"), b -> this.minecraft.setScreenAndShow(new P2PScreen(self)))
                .bounds(6, 6, 44, 20).build());
    }
}
