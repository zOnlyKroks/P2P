package de.zonlykroks.p2p.client;

import com.terraformersmc.modmenu.api.ConfigScreenFactory;
import com.terraformersmc.modmenu.api.ModMenuApi;
import org.jspecify.annotations.NonNull;

/** ModMenu integration: the "Configure" button opens the P2P settings screen. Only loaded when ModMenu is present. */
public class P2PModMenu implements ModMenuApi {

    @Override
    public @NonNull ConfigScreenFactory<?> getModConfigScreenFactory() {
        return P2PConfigScreen::new;
    }
}
