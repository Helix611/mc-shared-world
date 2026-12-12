package io.github.helix611.worldlink.client;

import io.github.helix611.worldlink.WorldLink;
import io.github.helix611.worldlink.net.NetworkDiagnostics;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

public class WorldLinkClient implements ClientModInitializer {
	@Override
	public void onInitializeClient() {
		ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> dispatcher.register(
				ClientCommands.literal("worldlink").then(
						ClientCommands.literal("netcheck").executes(ctx -> {
							runNetCheck(ctx.getSource());
							return 1;
						}))));
	}

	private static void runNetCheck(FabricClientCommandSource source) {
		source.sendFeedback(Component.literal("WorldLink: проверяю сеть, это займёт несколько секунд..."));
		NetworkDiagnostics.runAsync().whenComplete((report, error) -> Minecraft.getInstance().execute(() -> {
			if (error != null) {
				WorldLink.LOGGER.error("Network check failed", error);
				source.sendError(Component.literal("WorldLink: проверка сети не удалась: " + error.getMessage()));
				return;
			}
			report.format().forEach(line -> source.sendFeedback(Component.literal(line)));
		}));
	}
}
