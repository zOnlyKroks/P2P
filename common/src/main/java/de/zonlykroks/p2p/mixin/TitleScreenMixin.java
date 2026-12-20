package de.zonlykroks.p2p.mixin;

import de.zonlykroks.p2p.client.P2PScreen;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.components.events.GuiEventListener;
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

        Button options = null;
        String optionsLabel = Component.translatable("menu.options").getString();
        for (GuiEventListener listener : this.children()) {
            if (listener instanceof Button button && button.getMessage().getString().equals(optionsLabel)) {
                options = button;
                break;
            }
        }
        int y = options != null ? options.getBottom() + 4 : this.height / 4 + 48 + 96 + 24;
        y = Math.min(y, this.height - 32);
        int width = Math.min(200, this.width - 20);

        this.addRenderableWidget(Button.builder(Component.literal("P2P Multiplayer"), b -> this.minecraft.setScreenAndShow(new P2PScreen(self)))
                .bounds((this.width - width) / 2, y, width, 20)
                .tooltip(Tooltip.create(Component.literal("Host your world or join a friend over a direct peer-to-peer tunnel")))
                .build());
    }
}
