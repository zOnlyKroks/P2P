package de.zonlykroks.p2p;

import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;

@Mod(Constants.MOD_ID)
public class P2PMod {

    public P2PMod(IEventBus eventBus) {
        Constants.LOG.info("P2P multiplayer loaded ({} platform)", de.zonlykroks.p2p.platform.Services.PLATFORM.getPlatformName());
    }
}
