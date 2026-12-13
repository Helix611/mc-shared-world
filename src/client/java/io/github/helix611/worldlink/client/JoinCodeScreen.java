package io.github.helix611.worldlink.client;

import io.github.helix611.worldlink.WorldLink;
import io.github.helix611.worldlink.cloud.Provider;
import io.github.helix611.worldlink.net.Room;
import io.github.helix611.worldlink.net.TunnelGuest;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.network.chat.Component;

/** The guest's side: paste the host's code, send back the reply code, and join when the link is up. */
final class JoinCodeScreen extends Screen {
	private enum State { ENTER_CODE, PREPARING, WAITING_FOR_HOST, CHOOSE_CLOUD, CLOUD, FAILED }

	private static final int WIDTH = 300;

	/** The tunnel of the game in progress; closed when the player leaves. */
	private static TunnelGuest current;

	private final Screen parent;
	private volatile State state = State.ENTER_CODE;
	private State shown;
	private volatile String error = "";
	private String cloudStatus = "";
	private String typedCode = lastRoomCode();
	private TunnelGuest guest;

	/** Started by itself once shown: joining the host, or fetching from the given cloud. */
	private Runnable autoStart;

	JoinCodeScreen(Screen parent) {
		super(Component.literal("WorldLink: зайти к другу"));
		this.parent = parent;
	}

	/** Opens the screen and joins the world with this code right away. */
	static JoinCodeScreen joining(Screen parent, String code) {
		JoinCodeScreen s = new JoinCodeScreen(parent);
		s.typedCode = code;
		s.autoStart = s::startGuest;
		return s;
	}

	/** Opens the screen and downloads the world with this code from the cloud right away. */
	static JoinCodeScreen fetching(Screen parent, String code, Provider provider) {
		JoinCodeScreen s = new JoinCodeScreen(parent);
		s.typedCode = code;
		s.autoStart = () -> s.fetchFrom(List.of(provider));
		return s;
	}

	/** True while playing in a world joined with this code. */
	static boolean joinedWith(String roomCode) {
		return current != null && lastRoomCode().equals(roomCode);
	}

	static void leftGame() {
		if (current != null) {
			current.close();
			current = null;
		}
	}

	@Override
	protected void init() {
		shown = state;
		int x = width / 2 - WIDTH / 2;
		int y = height / 4;
		text(title, y);
		y += 24;
		switch (state) {
			case ENTER_CODE -> {
				text(Component.literal("Вставь код мира от друга (Ctrl+V):"), y);
				EditBox box = addRenderableWidget(new EditBox(font, x, y + 14, WIDTH, 20, Component.literal("Код мира")));
				box.setMaxLength(512);
				box.setValue(typedCode);
				box.setResponder(v -> typedCode = v);
				setInitialFocus(box);
				addRenderableWidget(Button.builder(Component.literal("Зайти"), b -> startGuest())
						.bounds(x, y + 44, WIDTH / 2 - 2, 20).build());
				addRenderableWidget(Button.builder(Component.literal("Назад"), b -> onClose())
						.bounds(x + WIDTH / 2 + 2, y + 44, WIDTH / 2 - 2, 20).build());
				addRenderableWidget(Button.builder(Component.literal("Скачать мир из облака"), b -> fetchWorld())
						.bounds(x, y + 68, WIDTH, 20).build());
			}
			case CHOOSE_CLOUD -> {
				text(Component.literal("В каком облаке лежит мир? Войти нужно будет один раз."), y);
				int row = y + 30;
				for (Provider provider : Provider.values()) {
					addRenderableWidget(Button.builder(Component.literal(provider.title), b -> fetchFrom(List.of(provider)))
							.bounds(x, row, WIDTH, 20).build());
					row += 24;
				}
				addRenderableWidget(Button.builder(Component.literal("Назад"), b -> {
					state = State.ENTER_CODE;
					rebuildWidgets();
				}).bounds(x, row + 6, WIDTH, 20).build());
			}
			case CLOUD -> {
				text(Component.literal(cloudStatus), y);
				addRenderableWidget(Button.builder(Component.literal("Назад"), b -> onClose())
						.bounds(x, y + 40, WIDTH, 20).build());
			}
			case PREPARING -> text(Component.literal("Ищу друга и подключаюсь..."), y);
			case WAITING_FOR_HOST -> {
				text(Component.literal("Отправь хосту этот ответный код (уже скопирован).\n"
						+ "Хост вводит в чат: /worldlink accept <код>"), y);
				EditBox box = addRenderableWidget(new EditBox(font, x, y + 26, WIDTH, 20, Component.literal("Ответный код")));
				box.setMaxLength(512);
				box.setValue(guest.replyCode());
				box.setEditable(false);
				box.moveCursorToStart(false);
				addRenderableWidget(Button.builder(Component.literal("Скопировать"),
						b -> minecraft.keyboardHandler.setClipboard(guest.replyCode()))
						.bounds(x, y + 52, WIDTH / 2 - 2, 20).build());
				addRenderableWidget(Button.builder(Component.literal("Отмена"), b -> onClose())
						.bounds(x + WIDTH / 2 + 2, y + 52, WIDTH / 2 - 2, 20).build());
				text(Component.literal("Жду, пока хост примет код..."), y + 82);
			}
			case FAILED -> {
				text(Component.literal(error), y);
				addRenderableWidget(Button.builder(Component.literal("Назад"), b -> {
					state = State.ENTER_CODE;
					rebuildWidgets();
				}).bounds(x, y + 40, WIDTH, 20).build());
			}
		}
	}

	private void text(Component message, int y) {
		MultiLineTextWidget w = new MultiLineTextWidget(0, y, message, font).setMaxWidth(WIDTH).setCentered(true);
		w.setX(width / 2 - w.getWidth() / 2);
		addRenderableWidget(w);
	}

	private void startGuest() {
		String code = typedCode.trim();
		if (code.isEmpty()) {
			return;
		}
		state = State.PREPARING;
		rebuildWidgets();
		// a world code joins by itself; a WLH- code is the manual exchange
		boolean manual = code.startsWith("WLH-");
		String playerName = minecraft.getUser().getName();
		CompletableFuture.supplyAsync(() -> {
			try {
				if (manual) {
					return TunnelGuest.start(code);
				}
				Room room = Room.parse(code);
				TunnelGuest joined = TunnelGuest.join(room, playerName);
				rememberRoomCode(room.code());
				return joined;
			} catch (IllegalArgumentException e) {
				throw e;
			} catch (Exception e) {
				throw new RuntimeException(e.getMessage(), e);
			}
		}).whenComplete((g, err) -> minecraft.execute(() -> {
			if (err != null) {
				fail(rootMessage(err));
				return;
			}
			if (minecraft.gui.screen() != this) {
				g.close();
				return;
			}
			guest = g;
			if (manual) {
				minecraft.keyboardHandler.setClipboard(g.replyCode());
				state = State.WAITING_FOR_HOST;
			}
			g.connected().whenComplete((path, linkErr) -> minecraft.execute(() -> {
				if (guest != g) {
					return;
				}
				if (linkErr != null) {
					guest = null;
					g.close();
					fail("Прямое соединение не получилось.\nПопробуйте наоборот: пусть хостом будешь ты.");
					return;
				}
				join(g);
			}));
		}));
	}

	private void fetchWorld() {
		if (typedCode.trim().isEmpty()) {
			cloudStatus = "Сначала вставь код мира (WL-...) в поле, потом нажми кнопку.";
			state = State.CLOUD;
			rebuildWidgets();
			return;
		}
		List<Provider> clouds;
		try {
			clouds = CloudControl.cloudsFor(typedCode.trim());
		} catch (IllegalArgumentException e) {
			cloudStatus = e.getMessage();
			state = State.CLOUD;
			rebuildWidgets();
			return;
		}
		if (clouds.isEmpty()) {
			state = State.CHOOSE_CLOUD;
			rebuildWidgets();
			return;
		}
		fetchFrom(clouds);
	}

	private void fetchFrom(List<Provider> clouds) {
		cloudStatus = "Связываюсь с облаком...";
		state = State.CLOUD;
		rebuildWidgets();
		CloudControl.fetch(typedCode.trim(), clouds, status -> {
			cloudStatus = status;
			if (minecraft.gui.screen() == this && state == State.CLOUD) {
				rebuildWidgets();
			}
		});
	}

	private void join(TunnelGuest g) {
		leftGame();
		current = g;
		guest = null;
		String address = "127.0.0.1:" + g.localPort();
		WorldLink.LOGGER.info("Direct link is up, joining through {}", address);
		ConnectScreen.startConnecting(parent, minecraft, ServerAddress.parseString(address),
				new ServerData("WorldLink", address, ServerData.Type.OTHER), false, null);
	}

	private static Path lastRoomFile() {
		return FabricLoader.getInstance().getConfigDir().resolve("worldlink-last.txt");
	}

	private static String lastRoomCode() {
		try {
			return Files.exists(lastRoomFile()) ? Files.readString(lastRoomFile()).trim() : "";
		} catch (IOException e) {
			return "";
		}
	}

	static void rememberRoomCode(String code) {
		try {
			Files.writeString(lastRoomFile(), code);
		} catch (IOException e) {
			WorldLink.LOGGER.warn("Could not remember the world code", e);
		}
	}

	private void fail(String message) {
		error = message;
		state = State.FAILED;
	}

	private static String rootMessage(Throwable t) {
		while (t.getCause() != null && t.getCause() != t) {
			t = t.getCause();
		}
		return t.getMessage();
	}

	@Override
	public void tick() {
		super.tick();
		if (autoStart != null) {
			Runnable start = autoStart;
			autoStart = null;
			start.run();
		}
		if (shown != state) {
			rebuildWidgets();
		}
	}

	@Override
	public void onClose() {
		if (guest != null) {
			guest.close();
			guest = null;
		}
		minecraft.setScreenAndShow(parent);
	}
}
