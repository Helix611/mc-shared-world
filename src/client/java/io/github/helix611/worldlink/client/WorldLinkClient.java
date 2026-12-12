package io.github.helix611.worldlink.client;

import com.mojang.brigadier.arguments.StringArgumentType;
import io.github.helix611.worldlink.WorldLink;
import io.github.helix611.worldlink.net.NetworkDiagnostics;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.network.chat.Component;

public class WorldLinkClient implements ClientModInitializer {
	@Override
	public void onInitializeClient() {
		ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> dispatcher.register(
				ClientCommands.literal("worldlink")
						.then(ClientCommands.literal("host").executes(ctx -> {
							HostControl.host(ctx.getSource());
							return 1;
						}))
						.then(ClientCommands.literal("code").executes(ctx -> {
							HostControl.showManualCode(ctx.getSource());
							return 1;
						}))
						.then(ClientCommands.literal("accept")
								.then(ClientCommands.argument("code", StringArgumentType.greedyString()).executes(ctx -> {
									HostControl.accept(ctx.getSource(), StringArgumentType.getString(ctx, "code"));
									return 1;
								})))
						.then(ClientCommands.literal("stop").executes(ctx -> {
							HostControl.stop();
							ctx.getSource().sendFeedback(Component.literal("Друзья больше не смогут зайти по коду."));
							return 1;
						}))
						.then(ClientCommands.literal("cloud").executes(ctx -> {
							CloudControl.enable(ctx.getSource());
							return 1;
						}))
						.then(ClientCommands.literal("trust")
								.then(ClientCommands.argument("name", StringArgumentType.word()).executes(ctx -> {
									CloudControl.trust(ctx.getSource(), StringArgumentType.getString(ctx, "name"));
									return 1;
								})))
						.then(ClientCommands.literal("netcheck").executes(ctx -> {
							runNetCheck(ctx.getSource());
							return 1;
						}))));

		// the guest's way in: a button in the multiplayer menu
		ScreenEvents.AFTER_INIT.register((client, screen, w, h) -> {
			if (screen instanceof JoinMultiplayerScreen) {
				Screens.getWidgets(screen).add(Button.builder(Component.literal("WorldLink"),
						b -> client.setScreenAndShow(new JoinCodeScreen(screen))).bounds(5, 5, 90, 20).build());
			}
		});

		ServerLifecycleEvents.SERVER_STOPPING.register(server -> HostControl.stop());
		ServerLifecycleEvents.SERVER_STOPPED.register(CloudControl::worldClosed);
		ServerLifecycleEvents.SERVER_STARTED.register(CloudControl::opened);

		PayloadTypeRegistry.clientboundPlay().register(AccessPayload.TYPE, AccessPayload.CODEC);
		ClientPlayNetworking.registerGlobalReceiver(AccessPayload.TYPE, (payload, context) -> CloudControl.received(payload));
		ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> JoinCodeScreen.leftGame());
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
