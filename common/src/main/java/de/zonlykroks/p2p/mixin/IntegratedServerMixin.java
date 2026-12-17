package de.zonlykroks.p2p.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import de.zonlykroks.p2p.P2PConfig;
import de.zonlykroks.p2p.P2PManager;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(IntegratedServer.class)
public abstract class IntegratedServerMixin {

    //@Inject(method = "getMaxPlayers()I", at = @At("HEAD"), cancellable = true)
    @ModifyReturnValue(method = "getMaxPlayers", at = @At("RETURN"))
    private int p2p$overrideMaxPlayers(int original) {
        return P2PConfig.getMaxPlayers();
    }

    @Inject(method = "publishServer(Lnet/minecraft/server/MinecraftServer$MultiplayerScope;I)Z", at = @At("RETURN"))
    private void p2p$afterPublish(MinecraftServer.MultiplayerScope scope, int port, CallbackInfoReturnable<Boolean> cir) {
        if (Boolean.TRUE.equals(cir.getReturnValue())) {
            P2PManager.onPublished(port);
        }
    }

    @Inject(method = "unpublishServer()Z", at = @At("RETURN"))
    private void p2p$afterUnpublish(CallbackInfoReturnable<Boolean> cir) {
        if (Boolean.TRUE.equals(cir.getReturnValue())) {
            P2PManager.onUnpublished();
        }
    }

    @Inject(method = "stopServer()V", at = @At("HEAD"))
    private void p2p$onStopServer(CallbackInfo ci) {
        P2PManager.onUnpublished();
    }
}
