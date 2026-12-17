package de.zonlykroks.p2p;

import net.fabricmc.api.ModInitializer;

public class P2PMod implements ModInitializer {

    @Override
    public void onInitialize() {
        P2PConfig.load();
        Constants.LOG.info("P2P multiplayer loaded ({} platform, max players cap {})",
                de.zonlykroks.p2p.platform.Services.PLATFORM.getPlatformName(), P2PConfig.getMaxPlayers());
    }
}
