package io.github.helix611.worldlink.client;

import io.github.helix611.worldlink.WorldLink;
import io.github.helix611.worldlink.cloud.CloudAuth;
import io.github.helix611.worldlink.cloud.CloudLock;
import io.github.helix611.worldlink.cloud.CloudStore;
import io.github.helix611.worldlink.cloud.CloudSync;
import io.github.helix611.worldlink.cloud.Provider;
import io.github.helix611.worldlink.cloud.WorldPackage;
import io.github.helix611.worldlink.net.Room;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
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
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;

/** The world in the cloud, in game: sign-in, saving after the world is closed, fetching before it is opened. */
final class CloudControl {
	/** Which cloud a world folder is kept in. Worlds from before there was a choice have none and are on Google. */
	private static final String PROVIDER_FILE = "worldlink-cloud-provider.txt";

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
	/** Set when the player leaves only to join the host or to fetch a newer copy: the world was not played. */
	private static volatile boolean skipUpload;

	private static ExecutorService queue() {
		ThreadPoolExecutor queue = new ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
				r -> new Thread(r, "WorldLink cloud"));
		queue.allowCoreThreadTimeOut(true);
		return queue;
	}

	private CloudControl() {
	}

	/** Outside the game folder, so every launcher profile shares the sign-ins. */
	private static Path home() {
		return Path.of(System.getProperty("user.home"), ".worldlink");
	}

	private static Path ownToken(Provider provider) {
		return home().resolve(provider.key() + "-token");
	}

	/** Access to one world, given by its owner. */
	private static Path sharedToken(Room room, Provider provider) {
		// Google access from version 0.4 had no cloud in its name.
		String name = provider == Provider.GOOGLE && Files.exists(home().resolve("worlds").resolve(CloudSync.id(room) + ".token"))
				? CloudSync.id(room) + ".token"
				: CloudSync.id(room) + "." + provider.key() + ".token";
		return home().resolve("worlds").resolve(name);
	}

	/** A friend uses the access the owner gave for this world; otherwise the player's own sign-in. */
	private static CloudAuth auth(Room room, Provider provider) throws IOException {
		Path shared = sharedToken(room, provider);
		return new CloudAuth(provider, Files.exists(shared) ? shared : ownToken(provider));
	}

	private static Provider provider(Path world) throws IOException {
		Path file = world.resolve(PROVIDER_FILE);
		return Files.exists(file) ? Provider.parse(Files.readString(file)) : Provider.GOOGLE;
	}

	private static void signIn(CloudAuth auth, BiConsumer<String, String> showCode) throws IOException, InterruptedException {
		if (!auth.signedIn()) {
			auth.signIn(showCode);
		}
	}

	/** /worldlink cloud: shows which cloud the world is in, or offers the choice. */
	static void showChoice(FabricClientCommandSource source) {
		IntegratedServer server = Minecraft.getInstance().getSingleplayerServer();
		if (server == null) {
			source.sendError(Component.literal("Это работает только в твоём одиночном мире."));
			return;
		}
		Path world = worldPath(server);
		try {
			if (CloudSync.enabled(world)) {
				source.sendFeedback(Component.literal("Облако уже включено: " + provider(world).title + "."));
			}
		} catch (IOException | IllegalArgumentException e) {
			WorldLink.LOGGER.warn("Unreadable cloud choice in {}", world, e);
		}
		MutableComponent line = Component.literal("Где хранить мир? ");
		for (Provider provider : Provider.values()) {
			String command = "/worldlink cloud " + provider.key();
			line.append(Component.literal("[" + provider.title + "]").withStyle(style -> style
					.withColor(ChatFormatting.AQUA)
					.withUnderlined(true)
					.withClickEvent(new ClickEvent.RunCommand(command))
					.withHoverEvent(new HoverEvent.ShowText(Component.literal(command)))));
			line.append(" ");
		}
		source.sendFeedback(line);
		source.sendFeedback(Component.literal("Нажми на облако или напиши, например, /worldlink cloud yandex")
				.withStyle(ChatFormatting.GRAY));
	}

	/** /worldlink cloud <name>: signs in if needed and keeps the open world in that cloud. */
	static void enable(FabricClientCommandSource source, String choice) {
		Minecraft mc = Minecraft.getInstance();
		IntegratedServer server = mc.getSingleplayerServer();
		if (server == null) {
			source.sendError(Component.literal("Это работает только в твоём одиночном мире."));
			return;
		}
		Provider provider;
		try {
			provider = Provider.parse(choice);
		} catch (IllegalArgumentException e) {
			source.sendError(Component.literal("Нет такого облака: " + choice + ". Есть google и yandex."));
			return;
		}
		Path world = worldPath(server);
		CompletableFuture.runAsync(() -> {
			try {
				Room room = HostControl.loadRoom(world.resolve(HostControl.CODE_FILE));
				signIn(auth(room, provider), (url, code) -> mc.execute(() -> {
					mc.keyboardHandler.setClipboard(code);
					source.sendFeedback(Component.literal("Открой " + url + " и введи код " + code + " (скопирован).")
							.withStyle(style -> style.withColor(ChatFormatting.AQUA)
									.withClickEvent(new ClickEvent.OpenUrl(URI.create(url)))));
				}));
				boolean moved = CloudSync.enabled(world) && provider(world) != provider;
				if (moved) {
					// The new cloud has nothing yet, so the next save starts the copy there.
					CloudSync.reset(world);
				}
				CloudSync.enable(world);
				Files.writeString(world.resolve(PROVIDER_FILE), provider.key());
				opened(server);
				mc.execute(() -> source.sendFeedback(Component.literal("Облако включено: " + provider.title
						+ ". Мир будет сохраняться туда, когда ты из него выходишь."
						+ (moved ? " Копия в прежнем облаке больше не обновляется." : ""))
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
			if (HostControl.opensByItself(world)) {
				whenInWorld(server, HostControl::hostQuietly);
			}
			return;
		}
		String player = Minecraft.getInstance().getUser().getName();
		QUEUE.execute(() -> {
			stopRefreshing();
			otherPlayer = null;
			try {
				Room room = Room.parse(Files.readString(world.resolve(HostControl.CODE_FILE)));
				Provider provider = provider(world);
				CloudStore store = provider.store(auth(room, provider));
				CloudLock taken = new CloudLock(store, room, installId(), player);
				String other = taken.acquire();
				if (other != null) {
					otherPlayer = other;
					whenInWorld(server, () -> askToJoin(other, room));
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
				if (new CloudSync(store).outdated(world, room)) {
					whenInWorld(server, () -> askToFetch(room, provider, HostControl.opensByItself(world)));
				} else if (HostControl.opensByItself(world)) {
					// a shared world opens for friends by itself, so whoever comes later can just join
					whenInWorld(server, HostControl::hostQuietly);
				}
			} catch (Exception e) {
				WorldLink.LOGGER.warn("Could not check the cloud", e);
				toast("Нет связи с облаком", e.getMessage());
			}
		});
	}

	/** Runs the action on the game thread once the player stands in this world; the server starts earlier. */
	private static void whenInWorld(MinecraftServer server, Runnable action) {
		Minecraft mc = Minecraft.getInstance();
		int[] tries = {0};
		ScheduledFuture<?>[] poll = new ScheduledFuture<?>[1];
		poll[0] = TIMER.scheduleAtFixedRate(() -> mc.execute(() -> {
			if (poll[0] == null || poll[0].isCancelled()) {
				return;
			}
			if (mc.getSingleplayerServer() != server || ++tries[0] > 120) {
				poll[0].cancel(false);
			} else if (mc.player != null && mc.gui.screen() == null) {
				poll[0].cancel(false);
				action.run();
			}
		}), 500, 500, TimeUnit.MILLISECONDS);
	}

	private static void askToJoin(String other, Room room) {
		Minecraft mc = Minecraft.getInstance();
		mc.setScreenAndShow(new NoticeScreen("Этот мир сейчас открыт у " + other,
				"Можно зайти к нему и играть вместе. Если играть отдельно, твои изменения сохранятся "
						+ "только отдельной копией, основной мир останется у " + other + ".",
				List.of(new NoticeScreen.Choice("Зайти к " + other, () -> leaveFor(
								JoinCodeScreen.joining(multiplayerMenu(), room.code()))),
						new NoticeScreen.Choice("Играть отдельно", () -> mc.setScreenAndShow(null)))));
	}

	private static void askToFetch(Room room, Provider provider, boolean open) {
		Minecraft mc = Minecraft.getInstance();
		mc.setScreenAndShow(new NoticeScreen("В облаке мир новее",
				"Пока тебя не было, в этом мире играли. Скачай новую версию, иначе твоя "
						+ "сохранится только отдельной копией. Нынешняя останется в worldlink-backups.",
				List.of(new NoticeScreen.Choice("Выйти и скачать", () -> leaveFor(
								JoinCodeScreen.fetching(multiplayerMenu(), room.code(), provider))),
						new NoticeScreen.Choice("Играть эту версию", () -> {
							mc.setScreenAndShow(null);
							if (open) {
								HostControl.hostQuietly();
							}
						}))));
	}

	private static net.minecraft.client.gui.screens.Screen multiplayerMenu() {
		return new net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen(
				new net.minecraft.client.gui.screens.TitleScreen());
	}

	/** Leaves the world without sending it to the cloud: nothing was played in it. */
	private static void leaveFor(net.minecraft.client.gui.screens.Screen next) {
		skipUpload = true;
		Minecraft.getInstance().disconnect(next, false);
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
				Provider provider = provider(world);
				if (Files.exists(sharedToken(room, provider))) {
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
				ServerPlayNetworking.send(friend, new AccessPayload(room.code(), provider.key(), auth(room, provider).refreshToken()));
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
			Path file = sharedToken(Room.parse(access.roomCode()), Provider.parse(access.provider()));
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
		if (skipUpload) {
			skipUpload = false;
			QUEUE.execute(() -> {
				CloudLock taken = lock;
				otherPlayer = null;
				stopRefreshing();
				try {
					if (taken != null) {
						taken.release();
					}
				} catch (Exception e) {
					WorldLink.LOGGER.warn("Could not release the world lock", e);
				}
			});
			return;
		}
		try {
			Room room = Room.parse(Files.readString(world.resolve(HostControl.CODE_FILE)));
			Provider provider = provider(world);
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
				upload(packed, world, room, provider, beside);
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

	private static void upload(Path packed, Path world, Room room, Provider provider, boolean beside) {
		try {
			CloudSync sync = new CloudSync(provider.store(auth(room, provider)));
			// Whoever had the world first keeps the main copy.
			CloudSync.Upload result = beside ? sync.uploadCopy(packed, room) : sync.upload(packed, world, room);
			if (result == CloudSync.Upload.SAVED) {
				toast("Мир сохранён: " + provider.title, "");
			} else {
				toast("Основной мир не заменён", "Твоя версия сохранена отдельной копией: " + provider.title + ".");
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

	/**
	 * The clouds worth looking in for this world without asking the player: the one its folder names, the ones a
	 * friend gave access to, then the ones the player is signed in to. Empty means the player has to pick.
	 */
	static List<Provider> cloudsFor(String code) {
		Room room = Room.parse(code);
		Set<Provider> clouds = new LinkedHashSet<>();
		try {
			Path world = findWorld(Minecraft.getInstance().getLevelSource().getBaseDir(), room);
			if (CloudSync.enabled(world)) {
				clouds.add(provider(world));
			}
		} catch (IOException | IllegalArgumentException e) {
			WorldLink.LOGGER.warn("Could not read the local copy of the world", e);
		}
		for (Provider provider : Provider.values()) {
			if (Files.exists(sharedToken(room, provider))) {
				clouds.add(provider);
			}
		}
		for (Provider provider : Provider.values()) {
			if (Files.exists(ownToken(provider))) {
				clouds.add(provider);
			}
		}
		return List.copyOf(clouds);
	}

	/**
	 * Fetches the world with this code into the saves folder, looking in {@code clouds} in order.
	 * {@code status} is called on the game thread.
	 */
	static CompletableFuture<Void> fetch(String code, List<Provider> clouds, Consumer<String> status) {
		Minecraft mc = Minecraft.getInstance();
		Consumer<String> say = text -> mc.execute(() -> status.accept(text));
		return CompletableFuture.runAsync(() -> {
			try {
				Room room = Room.parse(code);
				Path saves = mc.getLevelSource().getBaseDir();
				Path world = findWorld(saves, room);
				for (Provider provider : clouds) {
					CloudAuth auth = auth(room, provider);
					signIn(auth, (url, userCode) -> {
						mc.execute(() -> mc.keyboardHandler.setClipboard(userCode));
						say.accept("Вход: " + provider.title + ".\nОткрой " + url + "\nи введи код " + userCode + " (скопирован).");
					});
					WorldLink.LOGGER.info("Looking for the world in {}", provider);
					say.accept("Проверяю " + provider.title + "...");
					Path backup = mc.gameDirectory.toPath().resolve("worldlink-backups")
							.resolve(world.getFileName() + "-" + System.currentTimeMillis());
					CloudStore store = provider.store(auth);
					CloudSync.Download result = new CloudSync(store).download(world, backup, room);
					if (result == CloudSync.Download.NOT_IN_CLOUD) {
						continue;
					}
					Files.writeString(world.resolve(PROVIDER_FILE), provider.key());
					if (result == CloudSync.Download.DOWNLOADED) {
						PlayerOwner.forget(world);
					}
					String other = new CloudLock(store, room, installId(), mc.getUser().getName()).holder();
					String warning = other == null ? "" : "\nСейчас в нём играет " + other + ", подожди, пока выйдет.";
					say.accept((result == CloudSync.Download.DOWNLOADED
							? "Свежий мир скачан: " + world.getFileName() + ".\nОткрой его в одиночной игре."
							: "У тебя уже свежая версия: " + world.getFileName() + ".") + warning);
					return;
				}
				say.accept("Мира с таким кодом нет ни в одном облаке, куда ты вошёл.");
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
