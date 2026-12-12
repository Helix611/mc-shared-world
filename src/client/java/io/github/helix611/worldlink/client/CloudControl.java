package io.github.helix611.worldlink.client;

import io.github.helix611.worldlink.WorldLink;
import io.github.helix611.worldlink.cloud.CloudSync;
import io.github.helix611.worldlink.cloud.DriveClient;
import io.github.helix611.worldlink.cloud.GoogleAuth;
import io.github.helix611.worldlink.cloud.WorldPackage;
import io.github.helix611.worldlink.net.Room;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.stream.Stream;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

/** The world in the cloud, in game: sign-in, saving after the world is closed, fetching before it is opened. */
final class CloudControl {
	/** One transfer at a time, in order: a download must not overtake the upload of the same world. */
	private static final ExecutorService QUEUE = Executors.newSingleThreadExecutor(r -> new Thread(r, "WorldLink cloud"));
	private static final SystemToast.SystemToastId TOAST = new SystemToast.SystemToastId(8000L);

	private CloudControl() {
	}

	private static GoogleAuth auth() throws IOException {
		// Outside the game folder, so every launcher profile shares one sign-in.
		return new GoogleAuth(Path.of(System.getProperty("user.home"), ".worldlink", "google-token"));
	}

	/** /worldlink cloud: signs in if needed and marks the open world to be saved to the cloud. */
	static void enable(FabricClientCommandSource source) {
		Minecraft mc = Minecraft.getInstance();
		IntegratedServer server = mc.getSingleplayerServer();
		if (server == null) {
			source.sendError(Component.literal("Это работает только в твоём одиночном мире."));
			return;
		}
		Path world = worldPath(server);
		GoogleAuth auth;
		try {
			auth = auth();
		} catch (IOException e) {
			source.sendError(Component.literal(e.getMessage()));
			return;
		}
		CompletableFuture.runAsync(() -> {
			try {
				if (!auth.signedIn()) {
					auth.signIn((url, code) -> mc.execute(() -> {
						mc.keyboardHandler.setClipboard(code);
						source.sendFeedback(Component.literal("Открой " + url + " и введи код " + code + " (скопирован).")
								.withStyle(style -> style.withColor(ChatFormatting.AQUA)
										.withClickEvent(new ClickEvent.OpenUrl(URI.create(url)))));
					}));
				}
				HostControl.loadRoom(world.resolve(HostControl.CODE_FILE));
				CloudSync.enable(world);
				mc.execute(() -> source.sendFeedback(Component.literal(
						"Облако включено. Мир будет сохраняться на Google Диск, когда ты из него выходишь.")
						.withStyle(ChatFormatting.GREEN)));
			} catch (Exception e) {
				WorldLink.LOGGER.error("Could not enable the cloud", e);
				mc.execute(() -> source.sendError(Component.literal("Облако не включилось: " + e.getMessage())));
			}
		});
	}

	/** Called on the server thread once the world is fully saved and closed. */
	static void worldClosed(MinecraftServer server) {
		Path world = worldPath(server);
		if (!CloudSync.enabled(world)) {
			return;
		}
		try {
			Room room = Room.parse(Files.readString(world.resolve(HostControl.CODE_FILE)));
			Path packed = Files.createTempFile("worldlink", ".wlw");
			// Packed here, while nothing else can touch the folder; only the upload goes to the background.
			WorldPackage.pack(world, packed, room.worldKey());
			toast("Отправляю мир в облако...", "Не закрывай игру.");
			// So the fetch screen already has the code of the world just played.
			JoinCodeScreen.rememberRoomCode(room.code());
			QUEUE.execute(() -> upload(packed, world, room));
		} catch (IOException | IllegalArgumentException e) {
			WorldLink.LOGGER.error("Could not pack the world", e);
			toast("Мир не сохранён в облако", e.getMessage());
		}
	}

	private static void upload(Path packed, Path world, Room room) {
		try {
			CloudSync.Upload result = new CloudSync(new DriveClient(auth())).upload(packed, world, room);
			if (result == CloudSync.Upload.SAVED) {
				toast("Мир сохранён в облако", "");
			} else {
				toast("В облаке мир новее!", "Твоя версия сохранена отдельной копией на Диске.");
			}
		} catch (Exception e) {
			WorldLink.LOGGER.error("Could not upload the world", e);
			toast("Мир не сохранён в облако", e.getMessage());
		} finally {
			try {
				Files.deleteIfExists(packed);
			} catch (IOException e) {
				WorldLink.LOGGER.warn("Could not delete {}", packed, e);
			}
		}
	}

	/** Fetches the world with this code into the saves folder. {@code status} is called on the game thread. */
	static CompletableFuture<Void> fetch(String code, Consumer<String> status) {
		Minecraft mc = Minecraft.getInstance();
		Consumer<String> say = text -> mc.execute(() -> status.accept(text));
		return CompletableFuture.runAsync(() -> {
			try {
				Room room = Room.parse(code);
				GoogleAuth auth = auth();
				if (!auth.signedIn()) {
					auth.signIn((url, userCode) -> {
						mc.execute(() -> mc.keyboardHandler.setClipboard(userCode));
						say.accept("Открой " + url + "\nи введи код " + userCode + " (скопирован).");
					});
				}
				WorldLink.LOGGER.info("Looking for the world in the cloud");
				say.accept("Проверяю облако...");
				Path saves = mc.getLevelSource().getBaseDir();
				Path world = findWorld(saves, room);
				Path backup = mc.gameDirectory.toPath().resolve("worldlink-backups")
						.resolve(world.getFileName() + "-" + System.currentTimeMillis());
				say.accept(switch (new CloudSync(new DriveClient(auth)).download(world, backup, room)) {
					case DOWNLOADED -> "Свежий мир скачан: " + world.getFileName() + ".\nОткрой его в одиночной игре.";
					case UP_TO_DATE -> "У тебя уже свежая версия: " + world.getFileName() + ".";
					case NOT_IN_CLOUD -> "Мира с таким кодом в твоём облаке нет.";
				});
			} catch (Exception e) {
				WorldLink.LOGGER.error("Could not fetch the world", e);
				say.accept("Не получилось: " + e.getMessage());
			}
		}, QUEUE);
	}

	/** The save that has this code, or a new folder name for it. */
	private static Path findWorld(Path saves, Room room) throws IOException {
		if (Files.isDirectory(saves)) {
			try (Stream<Path> worlds = Files.list(saves)) {
				for (Path world : worlds.toList()) {
					Path file = world.resolve(HostControl.CODE_FILE);
					if (Files.exists(file) && Files.readString(file).trim().equals(room.code())) {
						return world;
					}
				}
			}
		}
		return saves.resolve("WorldLink-" + CloudSync.id(room));
	}

	private static Path worldPath(MinecraftServer server) {
		// The game's path ends in "/.", which has no folder name.
		return server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
	}

	private static void toast(String title, String text) {
		Minecraft mc = Minecraft.getInstance();
		mc.execute(() -> SystemToast.addOrUpdate(mc.gui.toastManager(), TOAST, Component.literal(title),
				Component.literal(text == null ? "" : text)));
	}
}
