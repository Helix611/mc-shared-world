package io.github.helix611.worldlink.client;

import java.util.List;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** A question shown over the world, like "this world is open at a friend's: join them?". */
final class NoticeScreen extends Screen {
	record Choice(String label, Runnable action) {
	}

	private static final int WIDTH = 300;

	private final String text;
	private final List<Choice> choices;

	NoticeScreen(String title, String text, List<Choice> choices) {
		super(Component.literal(title));
		this.text = text;
		this.choices = choices;
	}

	@Override
	protected void init() {
		int x = width / 2 - WIDTH / 2;
		int y = height / 4;
		center(new MultiLineTextWidget(0, y, title.copy().withStyle(ChatFormatting.AQUA), font));
		MultiLineTextWidget body = new MultiLineTextWidget(0, y + 20, Component.literal(text), font);
		center(body.setMaxWidth(WIDTH).setCentered(true));
		int row = y + 30 + body.getHeight();
		for (Choice c : choices) {
			addRenderableWidget(Button.builder(Component.literal(c.label()), b -> c.action().run())
					.bounds(x, row, WIDTH, 20).build());
			row += 24;
		}
	}

	private void center(MultiLineTextWidget w) {
		w.setX(width / 2 - w.getWidth() / 2);
		addRenderableWidget(w);
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}
}
