package de.zonlykroks.p2p.client;

import net.neoforged.fml.ModContainer;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;

/** Client-only NeoForge hooks, kept in a separate class so a dedicated server never loads client classes. */
public final class P2PNeoForgeClient {

    private P2PNeoForgeClient() {
    }

    public static void init(ModContainer container) {
        // "Config" button in the NeoForge mod list.
        container.registerExtensionPoint(IConfigScreenFactory.class, (_, parent) -> new P2PConfigScreen(parent));
    }
}
