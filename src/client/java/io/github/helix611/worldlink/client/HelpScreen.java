package io.github.helix611.worldlink.client;

import java.util.List;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** The in-game manual, one topic per page. */
final class HelpScreen extends Screen {
	private record Page(String title, String text) {
	}

	private static final List<Page> PAGES = List.of(
			new Page("Позвать друга", """
					1. Зайди в свой мир.
					2. Напиши в чат /worldlink host
					3. Отправь другу код WL-... (он уже скопирован). Код у мира постоянный, отправить надо один раз.

					/worldlink host нужен один раз: потом мир сам открывается для друзей, когда ты в него заходишь.
					/worldlink stop закрывает вход, и мир больше не открывается сам.

					Заходить можно и с пиратских лаунчеров. Пускать только лицензию: /worldlink accounts licensed"""),
			new Page("Зайти к другу", """
					1. «Сетевая игра» → кнопка WorldLink слева вверху.
					2. Вставь код мира от друга (Ctrl+V).
					3. Нажми «Зайти».

					В следующий раз код уже будет в поле.
					Если соединиться не вышло, попробуйте наоборот: пусть хостом будет другой."""),
			new Page("Мир в облаке", """
					Напиши в своём мире /worldlink cloud и выбери облако: Google Диск или Яндекс Диск. Войти нужно один раз.

					Мир хранится в твоём аккаунте, мод видит только свою папку. Он отправляется туда каждый раз, когда ты из него выходишь. \
					Дождись «Мир сохранён» и только потом закрывай игру.

					Если мир уже открыт у друга, мод предложит зайти к нему."""),
			new Page("Скачать мир", """
					Нужно на другом компьютере или если в мир играл друг.

					1. «Сетевая игра» → WorldLink.
					2. Вставь код мира.
					3. «Скачать мир из облака».
					4. Открой мир в одиночной игре.

					Прежняя версия остаётся в папке worldlink-backups."""),
			new Page("Чтобы хостил друг", """
					Пока друг в твоём мире, напиши /worldlink trust ник

					Теперь он может скачать мир и захостить его без тебя.

					Осторожно: он получает доступ ко всем мирам, которые мод сохранил в твоё облако, и может их удалить. \
					Давай доступ только своим."""),
			new Page("Если что-то не так", """
					/worldlink netcheck проверяет сеть.

					Если не работают серверы встречи: хост пишет /worldlink code и отправляет код другу, \
					друг вставляет его и присылает ответный, хост вводит /worldlink accept код

					«Мир сейчас открыт»: в нём играет кто-то другой, подожди, пока он выйдет."""));

	private static final int WIDTH = 300;

	private final Screen parent;
	private int page;

	HelpScreen(Screen parent) {
		super(Component.literal("WorldLink: как пользоваться"));
		this.parent = parent;
	}

	@Override
	protected void init() {
		Page current = PAGES.get(page);
		int x = width / 2 - WIDTH / 2;
		int y = Math.max(8, height / 8);
		text(title.copy().withStyle(ChatFormatting.GRAY), y, true);
		text(Component.literal((page + 1) + "/" + PAGES.size() + ". " + current.title()).withStyle(ChatFormatting.AQUA), y + 16, true);
		text(Component.literal(current.text()), y + 36, false);

		int bottom = height - 28;
		Button previous = addRenderableWidget(Button.builder(Component.literal("< Назад"), b -> turn(-1))
				.bounds(x, bottom, 96, 20).build());
		previous.active = page > 0;
		addRenderableWidget(Button.builder(Component.literal("Закрыть"), b -> onClose()).bounds(x + 102, bottom, 96, 20).build());
		Button next = addRenderableWidget(Button.builder(Component.literal("Дальше >"), b -> turn(1))
				.bounds(x + 204, bottom, 96, 20).build());
		next.active = page < PAGES.size() - 1;
	}

	private void turn(int step) {
		page += step;
		rebuildWidgets();
	}

	private void text(Component message, int y, boolean centered) {
		MultiLineTextWidget widget = new MultiLineTextWidget(0, y, message, font).setMaxWidth(WIDTH).setCentered(centered);
		widget.setX(centered ? width / 2 - widget.getWidth() / 2 : width / 2 - WIDTH / 2);
		addRenderableWidget(widget);
	}

	@Override
	public void onClose() {
		minecraft.setScreenAndShow(parent);
	}
}
