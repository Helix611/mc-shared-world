package io.github.helix611.worldlink;

import net.fabricmc.api.ModInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class WorldLink implements ModInitializer {
	public static final String MOD_ID = "worldlink";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	@Override
	public void onInitialize() {
		LOGGER.info("WorldLink loaded");
	}
}
