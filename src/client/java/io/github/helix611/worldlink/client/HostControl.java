package io.github.helix611.worldlink.client;

import io.github.helix611.worldlink.WorldLink;
import io.github.helix611.worldlink.net.TunnelHost;
import java.util.concurrent.CompletableFuture;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.HttpUtil;

/** The host's side in game: opens the world and hands out the code. */
final class HostControl {
	private static TunnelHost host;
	private static boolean starting;

	private HostControl() {
	}

	static void host(FabricClientCommandSource source) {
		Minecraft mc = Minecraft.getInstance();
		IntegratedServer server = mc.getSingleplayerServer();
		if (server == null) {
			source.sendError(Component.literal("Это работает только в твоём одиночном мире."));
			return;
		}
		if (host != null) {
			showCode(source, host.code());
			return;
		}
		if (starting) {
			source.sendFeedback(Component.literal("Уже готовлю код, подожди пару секунд."));
			return;
		}
		if (!server.isPublished() && !server.publishServer(MinecraftServer.MultiplayerScope.LAN, HttpUtil.getAvailablePort())) {
			source.sendError(Component.literal("Не получилось открыть мир для сети."));
			return;
		}
		int port = server.getPort();
		starting = true;
		source.sendFeedback(Component.literal("Открываю мир для друзей..."));
		CompletableFuture.supplyAsync(() -> {
			try {
				return TunnelHost.start(port);
			} catch (Exception e) {
				throw new RuntimeException(e.getMessage(), e);
			}
		}).whenComplete((h, error) -> mc.execute(() -> {
			starting = false;
			if (error != null) {
				WorldLink.LOGGER.error("Could not start hosting", error);
				source.sendError(Component.literal("Не получилось: " + error.getCause().getMessage()));
				return;
			}
			if (mc.getSingleplayerServer() != server) {
				h.close();
				return;
			}
			host = h;
			showCode(source, h.code());
		}));
	}

	private static void showCode(FabricClientCommandSource source, String code) {
		Minecraft.getInstance().keyboardHandler.setClipboard(code);
		source.sendFeedback(Component.literal("Код для друга (уже скопирован, нажми чтобы скопировать снова):"));
		source.sendFeedback(Component.literal(code).withStyle(style -> style
				.withColor(ChatFormatting.AQUA)
				.withUnderlined(true)
				.withClickEvent(new ClickEvent.CopyToClipboard(code))
				.withHoverEvent(new HoverEvent.ShowText(Component.literal("Скопировать")))));
		source.sendFeedback(Component.literal("Друг вставит его в «Сетевая игра» → WorldLink и пришлёт ответный код. "
				+ "Введи его так: /worldlink accept <код>").withStyle(ChatFormatting.GRAY));
	}

	static void accept(FabricClientCommandSource source, String guestCode) {
		if (host == null) {
			source.sendError(Component.literal("Сначала открой мир: /worldlink host"));
			return;
		}
		CompletableFuture<?> link;
		try {
			link = host.accept(guestCode);
		} catch (IllegalArgumentException e) {
			source.sendError(Component.literal("Код не подошёл: " + e.getMessage()));
			return;
		}
		source.sendFeedback(Component.literal("Соединяюсь с другом напрямую..."));
		link.whenComplete((path, error) -> Minecraft.getInstance().execute(() -> {
			if (error != null) {
				source.sendError(Component.literal("Прямое соединение не получилось. "
						+ "Попробуйте наоборот: пусть хостом будет друг."));
			} else {
				source.sendFeedback(Component.literal("Связь есть (" + path + "), друг сейчас зайдёт.")
						.withStyle(ChatFormatting.GREEN));
			}
		}));
	}

	static void stop() {
		if (host != null) {
			host.close();
			host = null;
		}
	}
}
