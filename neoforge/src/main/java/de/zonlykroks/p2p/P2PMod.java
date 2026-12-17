package de.zonlykroks.p2p;

import de.zonlykroks.p2p.client.P2PNeoForgeClient;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLEnvironment;

@Mod(Constants.MOD_ID)
public class P2PMod {

    public P2PMod(IEventBus eventBus, ModContainer container) {
        P2PConfig.load();
        if (FMLEnvironment.getDist().isClient()) {
            P2PNeoForgeClient.init(container);
        }
        Constants.LOG.info("P2P multiplayer loaded ({} platform, max players cap {})",
                de.zonlykroks.p2p.platform.Services.PLATFORM.getPlatformName(), P2PConfig.getMaxPlayers());
    }
}
