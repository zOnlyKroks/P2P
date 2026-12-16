package de.zonlykroks.p2p.mixin;

import de.zonlykroks.p2p.P2PManager;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Detects when the singleplayer integrated server starts/stops being published to the network
 * ("Open to LAN" in the world options screen or the publish command) and starts/stops the P2P tunnel.
 */
@Mixin(IntegratedServer.class)
public abstract class IntegratedServerMixin {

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
