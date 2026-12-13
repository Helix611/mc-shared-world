# WorldLink

Мод для Minecraft (Fabric, 26.3): играть с друзьями в одном мире без сервера и без Realms.

- Друзья подключаются к хосту **напрямую**, без посредника: мод сам перебирает варианты (локалка, IPv6, UPnP, пробивка NAT) и берёт лучший.
- Мир можно хранить в своём облаке (Google Диск или Яндекс Диск) и передавать хост другу, пока тебя нет.
- Работает с любым лаунчером, где есть Fabric (официальный, TLauncher, Prism, MultiMC и другие), в том числе без лицензии.

Сайт: https://helix611.github.io/worldlink/ · Политика конфиденциальности: https://helix611.github.io/worldlink/privacy.html

## Установка

1. Поставь Fabric Loader для Minecraft 26.3 (0.19.3 или новее): https://fabricmc.net/use/installer/
2. Положи в папку `mods` файл WorldLink и Fabric API для 26.3: https://modrinth.com/mod/fabric-api
3. Запусти Minecraft с профилем Fabric.

Мод нужен у всех, кто играет вместе.

## Как играть

1. Хост заходит в свой мир и один раз пишет `/worldlink host`. Появится постоянный код мира (`WL-...`), его надо один раз отправить другу.
2. Друг: «Сетевая игра» → кнопка **WorldLink** → вставляет код → «Зайти». В следующий раз код уже подставлен.
3. Дальше мир открывается для друзей сам, когда хост в него заходит. `/worldlink stop` закрывает вход и снова делает мир одиночным.

Подробная инструкция есть в игре: кнопка «?» в главном меню или «Инструкция» в «Сетевой игре». Просто `/worldlink` показывает все команды.

Пиратские аккаунты пускаются по умолчанию (чужих не пускает код мира). Только лицензия: `/worldlink accounts licensed`.

Если серверы встречи недоступны: хост пишет `/worldlink code` и шлёт код `WLH-...`, друг вставляет его и присылает ответный, хост вводит `/worldlink accept <код>`. `/worldlink netcheck` проверяет сеть.

## Облако

- `/worldlink cloud` в своём мире: выбор облака (Google Диск или Яндекс Диск) и вход один раз. Мир лежит в аккаунте хозяина, мод видит только свою папку. Мир отправляется туда каждый раз, когда ты из него выходишь, и шифруется ключом из кода мира.
- `/worldlink trust <ник>`: друг, который сейчас в мире, получает доступ к облаку этого мира и может скачивать и хостить его сам.
- «Сетевая игра» → **WorldLink** → код мира → «Скачать мир из облака». Прежняя версия остаётся в папке `worldlink-backups`.
- Если мир уже открыт у друга, мод предложит зайти к нему. Если в облаке версия новее, предложит скачать её.

## Нашли ошибку?

Пишите в Discord: **helix0611_70294** или в [Issues](https://github.com/Helix611/mc-shared-world/issues). Приложите `logs/latest.log` из папки игры.

## Сборка

Нужен JDK 25.

```
gradlew build      # мод появится в build/libs
gradlew netDiag    # проверка сети без запуска игры
gradlew tunnelTest # проверка туннеля: хост и гость на одном компьютере
gradlew runClient  # запустить игру с модом
```

Для облаков нужны `google-client.json` (OAuth-клиент Google типа «TVs and Limited Input devices») и `yandex-client.json` (`{"client_id":..., "client_secret":...}` приложения Яндекс ID с правом `cloud_api:disk.app_folder`) в корне проекта; в репозиторий они не входят. Без них мод собирается, но облака не работают.
Проверки: `gradlew worldTest` (упаковка и шифрование), `gradlew storeTest --args=yandex` (вход и файлы), `gradlew cloudTest --args=yandex` (синхронизация и замок); без `--args` проверяется Google.

## Лицензия

[GPL-3.0](LICENSE). Код можно смотреть, изменять и распространять, но любая изменённая версия тоже должна быть открытой под GPL-3.0 и указывать автора.

---

# WorldLink (English)

A Fabric mod for Minecraft 26.3: play in one world with friends without a server or Realms. Players connect **directly**, with no relay; the mod tries LAN, IPv6, UPnP and NAT hole punching and picks the best path. A world can be kept in your own Google Drive or Yandex Disk, so a trusted friend can host it while you are away.

Install Fabric Loader 0.19.3+ and Fabric API for 26.3, put WorldLink in `mods`. The host types `/worldlink host` once and sends the world code; the friend uses Multiplayer → WorldLink. Type `/worldlink` in game for all commands.

Bugs: Discord **helix0611_70294** or [Issues](https://github.com/Helix611/mc-shared-world/issues). License: [GPL-3.0](LICENSE).
