package io.github.helix611.worldlink.client;

import io.github.helix611.worldlink.WorldLink;
import io.github.helix611.worldlink.net.Room;
import io.github.helix611.worldlink.net.TunnelHost;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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
import net.minecraft.world.level.storage.LevelResource;

/** The host's side in game: opens the world and hands out the code. */
final class HostControl {
	static final String CODE_FILE = "worldlink.txt";
	/** Holds "licensed" when only Mojang-checked accounts may join; missing means anyone with the code. */
	static final String ACCOUNTS_FILE = "worldlink-accounts.txt";

	private static TunnelHost host;
	private static Room room;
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
			showRoom(source);
			return;
		}
		if (starting) {
			source.sendFeedback(Component.literal("Уже открываю, подожди пару секунд."));
			return;
		}
		if (!server.isPublished() && !server.publishServer(MinecraftServer.MultiplayerScope.LAN, HttpUtil.getAvailablePort())) {
			source.sendError(Component.literal("Не получилось открыть мир для сети."));
			return;
		}
		applyAccounts(server);
		int port = server.getPort();
		try {
			Files.writeString(server.getWorldPath(LevelResource.ROOT).resolve(OPEN_FILE), "open");
		} catch (IOException e) {
			WorldLink.LOGGER.warn("Could not mark the world open", e);
		}
		Room worldRoom;
		try {
			worldRoom = loadRoom(server.getWorldPath(LevelResource.ROOT).resolve(CODE_FILE));
		} catch (IOException e) {
			WorldLink.LOGGER.error("Could not read the world code", e);
			source.sendError(Component.literal("Не получилось прочитать код мира: " + e.getMessage()));
			return;
		}
		starting = true;
		source.sendFeedback(Component.literal("Открываю мир для друзей..."));
		CompletableFuture.supplyAsync(() -> {
			try {
				TunnelHost h = TunnelHost.start(port);
				String problem = null;
				try {
					h.openRoom(worldRoom, (name, link) -> mc.execute(() -> report(source, name, link)));
				} catch (Exception e) {
					WorldLink.LOGGER.warn("Meeting servers unavailable", e);
					problem = e.getMessage();
				}
				return new Started(h, problem);
			} catch (Exception e) {
				throw new RuntimeException(e.getMessage(), e);
			}
		}).whenComplete((started, error) -> mc.execute(() -> {
			starting = false;
			if (error != null) {
				WorldLink.LOGGER.error("Could not start hosting", error);
				source.sendError(Component.literal("Не получилось: " + error.getCause().getMessage()));
				return;
			}
			if (mc.getSingleplayerServer() != server) {
				started.host().close();
				return;
			}
			host = started.host();
			if (started.problem() != null) {
				source.sendError(Component.literal(started.problem()));
				return;
			}
			room = worldRoom;
			showRoom(source);
		}));
	}

	private record Started(TunnelHost host, String problem) {
	}

	/**
	 * Written by /worldlink host, removed by /worldlink stop. A world with it opens for friends by itself;
	 * a world only played alone (even one kept in the cloud) never does. It travels with the world to the next host.
	 */
	static final String OPEN_FILE = "worldlink-open.txt";

	static boolean opensByItself(Path world) {
		return Files.exists(world.resolve(OPEN_FILE));
	}

	/** /worldlink stop: closes the way in and keeps it closed next time too. */
	static void stopByPlayer() {
		IntegratedServer server = Minecraft.getInstance().getSingleplayerServer();
		if (server != null) {
			try {
				Files.deleteIfExists(server.getWorldPath(LevelResource.ROOT).resolve(OPEN_FILE));
			} catch (IOException e) {
				WorldLink.LOGGER.warn("Could not unmark the world", e);
			}
		}
		stop();
	}

	/** Opens a shared world for friends by itself when it loads, so /worldlink host is needed only once. */
	static void hostQuietly() {
		Minecraft mc = Minecraft.getInstance();
		if (host != null || starting || mc.getConnection() == null) {
			return;
		}
		// Fabric makes the chat's command source a FabricClientCommandSource
		host((FabricClientCommandSource) mc.getConnection().getSuggestionsProvider());
	}

	private static boolean licensedOnly(MinecraftServer server) {
		try {
			Path file = server.getWorldPath(LevelResource.ROOT).resolve(ACCOUNTS_FILE);
			return Files.exists(file) && Files.readString(file).trim().equals("licensed");
		} catch (IOException e) {
			return false;
		}
	}

	/**
	 * By default the world lets in any account, also from launchers without a Mojang login:
	 * the world code already keeps strangers out. Only new logins are affected.
	 */
	private static void applyAccounts(MinecraftServer server) {
		server.setUsesAuthentication(licensedOnly(server));
	}

	static void accounts(FabricClientCommandSource source, String mode) {
		IntegratedServer server = Minecraft.getInstance().getSingleplayerServer();
		if (server == null) {
			source.sendError(Component.literal("Это работает только в твоём одиночном мире."));
			return;
		}
		if (mode != null) {
			if (!mode.equals("any") && !mode.equals("licensed")) {
				source.sendError(Component.literal("Напиши /worldlink accounts any или /worldlink accounts licensed"));
				return;
			}
			Path file = server.getWorldPath(LevelResource.ROOT).resolve(ACCOUNTS_FILE);
			try {
				if (mode.equals("licensed")) {
					Files.writeString(file, "licensed");
				} else {
					Files.deleteIfExists(file);
				}
			} catch (IOException e) {
				source.sendError(Component.literal("Не получилось сохранить: " + e.getMessage()));
				return;
			}
			if (server.isPublished()) {
				applyAccounts(server);
			}
		}
		if (licensedOnly(server)) {
			source.sendFeedback(Component.literal("В этот мир пускаются только лицензионные аккаунты. "
					+ "Пускать всех: /worldlink accounts any"));
		} else {
			source.sendFeedback(Component.literal("В этот мир пускаются любые аккаунты, и с пиратских лаунчеров тоже. "
					+ "Только лицензия: /worldlink accounts licensed"));
		}
		source.sendFeedback(Component.literal("Не переключай без нужды: у лицензионных игроков вещи и позиция "
				+ "в разных режимах хранятся отдельно.").withStyle(ChatFormatting.GRAY));
	}

	/** The world keeps its code in its own folder, so it stays the same and moves with the world. */
	static Room loadRoom(Path file) throws IOException {
		if (Files.exists(file)) {
			try {
				return Room.parse(Files.readString(file));
			} catch (IllegalArgumentException e) {
				WorldLink.LOGGER.warn("Broken world code in {}, making a new one", file);
			}
		}
		Room fresh = Room.create();
		Files.writeString(file, fresh.code());
		return fresh;
	}

	private static void showRoom(FabricClientCommandSource source) {
		if (room == null) {
			showManualCode(source);
			return;
		}
		showCopyable(source, "Код этого мира (скопирован). Он постоянный, другу хватит отправить один раз:", room.code());
		source.sendFeedback(Component.literal("Друг вставляет его в «Сетевая игра» → WorldLink. "
				+ "Теперь этот мир будет открываться для друзей сам, когда ты в него заходишь. /worldlink stop - закрыть.").withStyle(ChatFormatting.GRAY));
	}

	private static void report(FabricClientCommandSource source, String name, CompletableFuture<?> link) {
		source.sendFeedback(Component.literal(name + " подключается..."));
		link.whenComplete((path, error) -> Minecraft.getInstance().execute(() -> {
			if (error != null) {
				source.sendError(Component.literal("С " + name + " прямое соединение не получилось. "
						+ "Попробуйте наоборот: пусть хостом будет друг."));
			} else {
				source.sendFeedback(Component.literal("Связь с " + name + " есть (" + path + ").")
						.withStyle(ChatFormatting.GREEN));
			}
		}));
	}

	static void showManualCode(FabricClientCommandSource source) {
		if (host == null) {
			source.sendError(Component.literal("Сначала открой мир: /worldlink host"));
			return;
		}
		showCopyable(source, "Запасной код для обмена вручную (скопирован):", host.code());
		source.sendFeedback(Component.literal("Друг вставит его в «Сетевая игра» → WorldLink и пришлёт ответный код. "
				+ "Введи его так: /worldlink accept <код>").withStyle(ChatFormatting.GRAY));
	}

	private static void showCopyable(FabricClientCommandSource source, String title, String code) {
		Minecraft.getInstance().keyboardHandler.setClipboard(code);
		source.sendFeedback(Component.literal(title));
		source.sendFeedback(Component.literal(code).withStyle(style -> style
				.withColor(ChatFormatting.AQUA)
				.withUnderlined(true)
				.withClickEvent(new ClickEvent.CopyToClipboard(code))
				.withHoverEvent(new HoverEvent.ShowText(Component.literal("Скопировать")))));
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
		room = null;
	}
}
