package de.zonlykroks.p2p;

import net.fabricmc.api.ModInitializer;

public class P2PMod implements ModInitializer {

    @Override
    public void onInitialize() {
        Constants.LOG.info("P2P multiplayer loaded ({} platform)", de.zonlykroks.p2p.platform.Services.PLATFORM.getPlatformName());
    }
}
