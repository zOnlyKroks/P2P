package de.zonlykroks.p2p.platform.services;

import java.nio.file.Path;

public interface IPlatformHelper {

    Path getConfigDirectory();

    String getPlatformName();
}
