package io.github.helix611.worldlink.client;

import io.github.helix611.worldlink.WorldLink;
import io.github.helix611.worldlink.cloud.CloudLock;
import io.github.helix611.worldlink.cloud.CloudSync;
import io.github.helix611.worldlink.cloud.DriveClient;
import io.github.helix611.worldlink.cloud.GoogleAuth;
import io.github.helix611.worldlink.cloud.WorldPackage;
import io.github.helix611.worldlink.net.Room;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;

/** The world in the cloud, in game: sign-in, saving after the world is closed, fetching before it is opened. */
final class CloudControl {
	/** One transfer at a time, in order: a download must not overtake the upload of the same world. */
	// Not a daemon, so a started upload is finished; the thread ends when idle, or the game could never exit.
	private static final ExecutorService QUEUE = queue();
	private static final SystemToast.SystemToastId TOAST = new SystemToast.SystemToastId(8000L);
	private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread thread = new Thread(r, "WorldLink lock");
		thread.setDaemon(true);
		return thread;
	});

	// Only touched from the queue thread.
	private static CloudLock lock;
	private static ScheduledFuture<?> refresh;
	private static String otherPlayer;

	private static ExecutorService queue() {
		ThreadPoolExecutor queue = new ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
				r -> new Thread(r, "WorldLink cloud"));
		queue.allowCoreThreadTimeOut(true);
		return queue;
	}

	private CloudControl() {
	}

	/** A friend uses the token the owner gave for this world; otherwise the player's own sign-in. */
	private static GoogleAuth auth(Room room) throws IOException {
		Path shared = tokenFile(room);
		return new GoogleAuth(Files.exists(shared) ? shared : home().resolve("google-token"));
	}

	/** Outside the game folder, so every launcher profile shares the sign-ins. */
	private static Path home() {
		return Path.of(System.getProperty("user.home"), ".worldlink");
	}

	private static Path tokenFile(Room room) {
		return home().resolve("worlds").resolve(CloudSync.id(room) + ".token");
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
		CompletableFuture.runAsync(() -> {
			try {
				Room room = HostControl.loadRoom(world.resolve(HostControl.CODE_FILE));
				GoogleAuth auth = auth(room);
				if (!auth.signedIn()) {
					auth.signIn((url, code) -> mc.execute(() -> {
						mc.keyboardHandler.setClipboard(code);
						source.sendFeedback(Component.literal("Открой " + url + " и введи код " + code + " (скопирован).")
								.withStyle(style -> style.withColor(ChatFormatting.AQUA)
										.withClickEvent(new ClickEvent.OpenUrl(URI.create(url)))));
					}));
				}
				CloudSync.enable(world);
				opened(server);
				mc.execute(() -> source.sendFeedback(Component.literal(
						"Облако включено. Мир будет сохраняться на Google Диск, когда ты из него выходишь.")
						.withStyle(ChatFormatting.GREEN)));
			} catch (Exception e) {
				WorldLink.LOGGER.error("Could not enable the cloud", e);
				mc.execute(() -> source.sendError(Component.literal("Облако не включилось: " + e.getMessage())));
			}
		});
	}

	/** Takes the "who is playing" note for a cloud world and keeps it fresh. Also used when the cloud is enabled. */
	static void opened(MinecraftServer server) {
		Path world = worldPath(server);
		if (!CloudSync.enabled(world)) {
			return;
		}
		String player = Minecraft.getInstance().getUser().getName();
		QUEUE.execute(() -> {
			stopRefreshing();
			otherPlayer = null;
			try {
				Room room = Room.parse(Files.readString(world.resolve(HostControl.CODE_FILE)));
				DriveClient drive = new DriveClient(auth(room));
				CloudLock taken = new CloudLock(drive, room, installId(), player);
				String other = taken.acquire();
				if (other != null) {
					otherPlayer = other;
					toast("Этот мир сейчас открыт: " + other, "Твои изменения сохранятся только отдельной копией.");
					return;
				}
				lock = taken;
				refresh = TIMER.scheduleAtFixedRate(() -> QUEUE.execute(() -> {
					try {
						if (lock == taken) {
							taken.acquire();
						}
					} catch (Exception e) {
						WorldLink.LOGGER.warn("Could not refresh the world lock", e);
					}
				}), CloudLock.REFRESH_SECONDS, CloudLock.REFRESH_SECONDS, TimeUnit.SECONDS);
				if (new CloudSync(drive).outdated(world, room)) {
					toast("В облаке мир новее!", "Выйди и скачай его, прежде чем играть.");
				}
			} catch (Exception e) {
				WorldLink.LOGGER.warn("Could not check the cloud", e);
				toast("Нет связи с облаком", e.getMessage());
			}
		});
	}

	private static void stopRefreshing() {
		if (refresh != null) {
			refresh.cancel(false);
			refresh = null;
		}
		lock = null;
	}

	/** /worldlink trust: gives a friend who is in the world the access to the owner's cloud. */
	static void trust(FabricClientCommandSource source, String name) {
		Minecraft mc = Minecraft.getInstance();
		IntegratedServer server = mc.getSingleplayerServer();
		if (server == null || !CloudSync.enabled(worldPath(server))) {
			source.sendError(Component.literal("Сначала зайди в свой мир и включи облако: /worldlink cloud"));
			return;
		}
		Path world = worldPath(server);
		server.execute(() -> {
			try {
				Room room = Room.parse(Files.readString(world.resolve(HostControl.CODE_FILE)));
				if (Files.exists(tokenFile(room))) {
					fail(source, "Давать доступ может только хозяин облака.");
					return;
				}
				ServerPlayer friend = server.getPlayerList().getPlayerByName(name);
				if (friend == null || friend.getGameProfile().name().equals(mc.getUser().getName())) {
					fail(source, "Друг " + name + " должен сейчас быть в твоём мире.");
					return;
				}
				if (!ServerPlayNetworking.canSend(friend, AccessPayload.TYPE)) {
					fail(source, "У " + name + " старая версия мода.");
					return;
				}
				ServerPlayNetworking.send(friend, new AccessPayload(room.code(), auth(room).refreshToken()));
				mc.execute(() -> source.sendFeedback(Component.literal(
						name + " теперь может скачивать и хостить этот мир.").withStyle(ChatFormatting.GREEN)));
			} catch (IOException | IllegalArgumentException e) {
				WorldLink.LOGGER.error("Could not share the access", e);
				fail(source, "Не получилось: " + e.getMessage());
			}
		});
	}

	private static void fail(FabricClientCommandSource source, String message) {
		Minecraft.getInstance().execute(() -> source.sendError(Component.literal(message)));
	}

	/** The friend's side of /worldlink trust. Only taken from the world joined with that very code. */
	static void received(AccessPayload access) {
		if (!JoinCodeScreen.joinedWith(access.roomCode())) {
			WorldLink.LOGGER.warn("Ignored cloud access for a world that was not joined by its code");
			return;
		}
		try {
			Path file = tokenFile(Room.parse(access.roomCode()));
			Files.createDirectories(file.getParent());
			Files.writeString(file, access.refreshToken());
			toast("Тебе дали доступ к миру", "Теперь его можно скачать и захостить.");
		} catch (IOException | IllegalArgumentException e) {
			WorldLink.LOGGER.error("Could not keep the cloud access", e);
			toast("Доступ не сохранился", e.getMessage());
		}
	}

	private static String installId() throws IOException {
		Path file = home().resolve("install-id");
		if (!Files.exists(file)) {
			Files.createDirectories(file.getParent());
			Files.writeString(file, UUID.randomUUID().toString());
		}
		return Files.readString(file).trim();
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
			QUEUE.execute(() -> {
				CloudLock taken = lock;
				boolean beside = otherPlayer != null;
				otherPlayer = null;
				stopRefreshing();
				upload(packed, world, room, beside);
				try {
					if (taken != null) {
						taken.release();
					}
				} catch (Exception e) {
					WorldLink.LOGGER.warn("Could not release the world lock", e);
				}
			});
		} catch (IOException | IllegalArgumentException e) {
			WorldLink.LOGGER.error("Could not pack the world", e);
			toast("Мир не сохранён в облако", e.getMessage());
		}
	}

	private static void upload(Path packed, Path world, Room room, boolean beside) {
		try {
			CloudSync sync = new CloudSync(new DriveClient(auth(room)));
			// Whoever had the world first keeps the main copy.
			CloudSync.Upload result = beside ? sync.uploadCopy(packed, room) : sync.upload(packed, world, room);
			if (result == CloudSync.Upload.SAVED) {
				toast("Мир сохранён в облако", "");
			} else {
				toast("Основной мир не заменён", "Твоя версия сохранена отдельной копией на Диске.");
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
				GoogleAuth auth = auth(room);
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
				DriveClient drive = new DriveClient(auth);
				CloudSync.Download result = new CloudSync(drive).download(world, backup, room);
				if (result == CloudSync.Download.DOWNLOADED) {
					PlayerOwner.forget(world);
				}
				String other = new CloudLock(drive, room, installId(), mc.getUser().getName()).holder();
				String warning = other == null ? "" : "\nСейчас в нём играет " + other + ", подожди, пока выйдет.";
				String text = switch (result) {
					case DOWNLOADED -> "Свежий мир скачан: " + world.getFileName() + ".\nОткрой его в одиночной игре.";
					case UP_TO_DATE -> "У тебя уже свежая версия: " + world.getFileName() + ".";
					case NOT_IN_CLOUD -> "Мира с таким кодом в твоём облаке нет.";
				};
				say.accept(text + warning);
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
