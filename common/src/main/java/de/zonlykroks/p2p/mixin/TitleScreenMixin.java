package de.zonlykroks.p2p.mixin;

import de.zonlykroks.p2p.client.P2PScreen;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(TitleScreen.class)
public abstract class TitleScreenMixin extends Screen {

    protected TitleScreenMixin(Component title) {
        super(title);
    }

    @Inject(method = "init()V", at = @At("TAIL"))
    private void p2p$addButton(CallbackInfo ci) {
        Screen self = this;
        this.addRenderableWidget(Button.builder(Component.literal("P2P"), b -> this.minecraft.setScreenAndShow(new P2PScreen(self)))
                .bounds(6, 6, 44, 20).build());
    }
}
