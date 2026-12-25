package de.zonlykroks.p2p.client;

import com.terraformersmc.modmenu.api.ConfigScreenFactory;
import com.terraformersmc.modmenu.api.ModMenuApi;
import org.jspecify.annotations.NonNull;

public class P2PModMenu implements ModMenuApi {

    @Override
    public @NonNull ConfigScreenFactory<?> getModConfigScreenFactory() {
        return P2PConfigScreen::new;
    }
}
