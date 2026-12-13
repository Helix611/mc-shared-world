**Play in one world with your friends — no server, no Realms, no relay.**

WorldLink connects players' games **directly**. The mod tries every way to reach a friend — same network, IPv6, UPnP, NAT hole punching — and picks the best one. Nothing goes through someone else's server.

## How it works
1. Open your world and type `/worldlink host` once. You get a permanent world code like `WL-XXXXX-...`.
2. Send the code to a friend. They open **Multiplayer → WorldLink**, paste it and join.
3. From then on the world opens for friends by itself whenever you play it. `/worldlink stop` makes it single-player again.

## World in your own cloud
Keep the world in **your own Google Drive or Yandex Disk** (`/worldlink cloud`). The mod sees only its own folder, and the world is encrypted with the world code.
Give a friend access with `/worldlink trust <name>`, and they can download the world and host it while you are away. If the world is already open at a friend's, the mod offers to join them; if the cloud has a newer copy, it offers to download it.

## Works everywhere
- Any launcher with Fabric: official, TLauncher, Prism, MultiMC and others
- Offline (non-premium) accounts are allowed by default; `/worldlink accounts licensed` to allow only licensed ones
- In-game guide: the **?** button in the main menu or **Instructions** in Multiplayer. `/worldlink` lists all commands.

## Requirements
Minecraft 26.3, Fabric Loader 0.19.3+, Fabric API. **Everyone who plays together needs the mod.**

## Bugs and questions
Discord: **helix0611_70294** · [GitHub Issues](https://github.com/Helix611/mc-shared-world/issues)
Please attach `logs/latest.log`.

[Privacy policy](https://helix611.github.io/worldlink/privacy.html) · Source code: [GitHub](https://github.com/Helix611/mc-shared-world) (GPL-3.0)

---

**Играйте с друзьями в одном мире без сервера и Realms.** Хост один раз пишет `/worldlink host` и отправляет другу код мира, друг заходит через «Сетевая игра» → WorldLink. Соединение прямое, без посредников. Мир можно хранить в своём Google Диске или Яндекс Диске и передавать хост другу. Работает с TLauncher и пиратскими аккаунтами.
Ошибки и вопросы — в Discord **helix0611_70294**.
