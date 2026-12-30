**[Horizon Voice Chat Install](https://github.com/exeHorizon423/horizon-Voice_Chat/releases/tag/Horizon_Voice_Chat)**
<p align="center">
  <img src="docs/images/banner.png" alt="Horizon Voice Chat" width="100%">
</p>

<p align="center">
  <b>Works with Minecraft Rust Edition <u>and</u> Java Edition.</b> The only condition: you can join a <b>Paper 26.3</b> server.
</p>

<p align="center">
  <b>Talk to your friends from a phone app while you play Minecraft.<br>No proximity needed. Built to focus on your voice.</b>
</p>

<p align="center">
  <img alt="Android 8.0+" src="https://img.shields.io/badge/Android-8.0%2B-6d28d9?style=for-the-badge&labelColor=0b1e2d">
  <img alt="Paper 26.3" src="https://img.shields.io/badge/Paper-26.3-6d28d9?style=for-the-badge&labelColor=0b1e2d">
  <img alt="App 3.1 and plugin 0.3" src="https://img.shields.io/badge/app%203.1%20%C2%B7%20plugin%200.3-6d28d9?style=for-the-badge&labelColor=0b1e2d">
  <img alt="All rights reserved" src="https://img.shields.io/badge/licence-all%20rights%20reserved-6d28d9?style=for-the-badge&labelColor=0b1e2d">
</p>

<p align="center">
  <code>#minecraft</code> <code>#voice-chat</code> <code>#paper-plugin</code> <code>#android</code> <code>#rust</code> <code>#kotlin</code> <code>#proximity-free</code> <code>#group-calls</code> <code>#opus</code> <code>#noise-suppression</code>
</p>

---

## Server preview

Screens from the app while it is connected to a Paper server.

<p align="center">
  <img src="docs/images/server-home.jpg" width="19%">
  <img src="docs/images/server-players.jpg" width="19%">
  <img src="docs/images/server-friends.jpg" width="19%">
  <img src="docs/images/server-groups.jpg" width="19%">
  <img src="docs/images/server-call.jpg" width="19%">
</p>
<p align="center"><sub>Home · Players · Friends · Groups · A group call with player heads</sub></p>

<p align="center">
  <img src="docs/images/server-panel.jpg" width="70%">
</p>
<p align="center"><sub>The floating icon over the game: tap it for mute, leave, create group and join group</sub></p>

## What it is

Horizon Voice Chat has **two parts**:

| Part | Runs on | Job |
|---|---|---|
| **Android app** | Each player's phone | Captures your voice, cleans it, plays everyone else's voice, shows a floating icon over the game. |
| **Paper plugin** | Your Minecraft server | Checks the player's name, handles friends, calls and groups, and relays voice. It never decodes or stores audio. |

## Features

- 📞 **1:1 calls** between friends, with ring, accept and decline.
- 👥 **Group calls** for up to 20 people. Everyone hears everyone.
- 🔒 **Group passwords.** Set one and only people who know it can join. No password means open to the whole server.
- 🗂️ **Browse all groups** on the server, with member count and a lock mark.
- 🙋 **Call screen like a real call:** you on top, everyone else below, each with their **Minecraft head**, and a ring lights up around whoever speaks. Heads are fetched from the public skin service minotar.net (the player name is sent to it); without internet, or for a name with no account, a letter is shown instead.
- 🔇 **Mute any person** and set their **volume from 0% to 200%**, just for you. It is remembered.
- 🎈 **Floating icon** over the game: green connected, red not connected, amber connecting, grey muted. Tap it for a panel where you can **mute, leave, create a group** (name, optional password) and **join a group** (every group is listed as *Protected* or *Not protected*) without leaving the game. The app opens only when you press *Open app*. Use your **own picture** if you like.
- 🎙️ **Voice-focused audio:** noise suppression, a speech gate, automatic gain and Opus. This reduces background noise, but we do **not** guarantee that all background noise is removed. Some may still come through.
- 🔐 **Encrypted voice.** Works on **premium and cracked (offline-mode) servers**, with the **whitelist on or off**.
- 🔊 **Plays on the loudspeaker by default**, with a **Voice volume** slider (100% to 300%) on Home and a Speaker / Earpiece button in calls.
- ✅ **All permissions on one screen**, with an *Allow everything* button.
- 🎮 **Game sound keeps playing** during calls.
- 🌐 **English, Hindi and Bengali.**

## Server mode and World mode

After you enter your name the app asks where you play:

| Mode | What it is | Status |
|---|---|---|
| **Server** | A Paper server with the Horizon Voice plugin. You enter its IP, TCP port and UDP port. | **Tested.** The plugin and the app are tested together against a real Paper 26.3 server in automatic tests, and on real phones. If you can join the server, you can connect. |
| **World** | A world opened to friends on the **same Wi-Fi**. No plugin and no IP: one phone **hosts** the voice room, and friends type that host's Minecraft name to find it. | **Not fully tested.** The host and the search by name are covered by automatic tests on one machine only. We **cannot promise** that World mode connects on every phone or network. |

World mode in short: the host presses *Host my world*; the others choose *World*, type the host's name and press Connect. Everyone must be on the same Wi-Fi or the host's hotspot. Some routers block phones from seeing each other (*client isolation*); if the friend is never found, try the hotspot of one phone. Groups, friends and passwords made in a World live on the host's phone and are separate from any server's.

## About background noise

The app uses **noise suppression (RNNoise)** and a **speech gate** to remove as much background noise as it can. Sometimes a little **light background noise still comes through**. This is **not a bug in the app**: no noise filter can tell every sound from a voice, so we cannot promise that all noise is removed, only that we try as hard as we can.

What helps most:
- Use a **headset or earbuds with a microphone**, and keep it close to your mouth.
- Play in a **quieter room**, away from fans, TVs and other voices.
- Do not use the **phone speaker** while talking, because the microphone then picks up the other person's voice too.
- Lower the other person's **volume slider** or **mute** them if they are the one making noise.

## Works with which launcher?

Works with **Minecraft Rust Edition (Horizon Launcher)** and **Java Edition**, with any launcher. The only condition is that you can join a **Paper 26.3** server.

The voice app is a **separate Android app, not a mod**. It does not open, change or read the game. It only talks to the **plugin on your Paper server**, so it does not matter which launcher you play with. What matters: you join **your Paper 26.3 server** with the **same username**, and you type that same name in the voice app. The game can run on the same phone, or on a PC while the voice app runs on the phone.

**Rust Edition launchers**

| Launcher | Link |
|---|---|
| Horizon Launcher (Rust Edition, desktop) | [playhorizon.dev](https://playhorizon.dev) |
| GDLauncher Carbon | [github.com/gorilla-devs/GDLauncher-Carbon](https://github.com/gorilla-devs/GDLauncher-Carbon) |
| rmcl | [github.com/objz/rmcl](https://github.com/objz/rmcl) |
| mcl | [github.com/objz/mcl](https://github.com/objz/mcl) |
| RCraft | [github.com/vdkvdev/RCraft](https://github.com/vdkvdev/RCraft) |
| Minelander | [github.com/jafkc2/minelander](https://github.com/jafkc2/minelander) |
| Qomicex | [github.com/Qomicex-Public/Qomicex.Tauri](https://github.com/Qomicex-Public/Qomicex.Tauri) |
| EthyrMC | [codeberg.org/verybinary/EthyrMC](https://codeberg.org/verybinary/EthyrMC) |
| 16Launcher (Rust Launcher) | [sourceforge.net/mirror/rust-launcher](https://sourceforge.net/mirror/rust-launcher/) |

**Mobile Rust Edition (Android)**

Minecraft Java 26.3 in Rust, on a phone or tablet. These are open-source projects found on GitHub, most of them unofficial ports of Horizon.

| Launcher | Link |
|---|---|
| Horizon Android | [github.com/saryu14-hyc/horizon-android](https://github.com/saryu14-hyc/horizon-android) |
| Block Launcher | [https://github.com/exeHorizon423/Block-Launcher](https://github.com/exeHorizon423/Block-lanucher) |
| Horizon Android (MocLG) | [github.com/MocLG/horizon-android](https://github.com/MocLG/horizon-android) |
| Starling (formerly Horizon Android) | [github.com/starling-client/starling](https://github.com/starling-client/starling) |
| MC Rusted Android | [github.com/protactinumisiser/MC-Rusted-Android](https://github.com/protactinumisiser/MC-Rusted-Android) |
| DiamondLauncher | [github.com/GoyDevv/DiamondLauncherRUST](https://github.com/GoyDevv/DiamondLauncherRUST) |
| RUSTDROID | [github.com/m1lkch4n/rustdroid](https://github.com/m1lkch4n/rustdroid) |
| Minecraft-rust-mobil (HORIZON Mobile) | [github.com/tatarhost/Minecraft-rust-mobil](https://github.com/tatarhost/Minecraft-rust-mobil) |
| Horizon for Android (Rayan-XOO) | [rayan-xoo.github.io](https://rayan-xoo.github.io/) |
| Lunex Launcher (early stage, its own page says it is not a working launcher yet) | [github.com/d3stiny-io/lunex-launcher](https://github.com/d3stiny-io/lunex-launcher) |

**Java Edition launchers (Android)**

| Launcher | Link |
|---|---|
| PojavLauncher | [github.com/PojavLauncherTeam/PojavLauncher](https://github.com/PojavLauncherTeam/PojavLauncher) |
| Amethyst (successor of PojavLauncher) | [github.com/AngelAuraMC/Amethyst-Android](https://github.com/AngelAuraMC/Amethyst-Android) |
| MojoLauncher | [github.com/MojoLauncher/MojoLauncher](https://github.com/MojoLauncher/MojoLauncher) |
| Zalith Launcher 2 | [github.com/ZalithLauncher/ZalithLauncher2](https://github.com/ZalithLauncher/ZalithLauncher2) |

**Java Edition launchers (PC)**

| Launcher | Link |
|---|---|
| Official Minecraft Launcher | [minecraft.net/download](https://www.minecraft.net/download) |

> ✅ **Tested on two real phones, and it works well on both.** These launchers are third-party projects; we are not affiliated with them.

### Bedrock Edition

Horizon Voice Chat is **only an app. It is not a mod** and it does not touch the game, so it does not care which edition you play. The only thing that has to be set up is the **plugin on the Paper server**.

Bedrock players can join a Paper server through **[GeyserMC](https://geysermc.org)** (a separate project, usually together with Floodgate). So a Bedrock player who joins your Paper server this way should also be able to connect the **voice app** to the same plugin and talk, the same as everyone else.

> **We have not tested this ourselves, so we cannot promise it.** One thing can get in the way: names that come through Geyser or Floodgate can differ from the name the server knows (Floodgate often adds a prefix to Bedrock names). The voice login matches **the exact name the server knows**, so if it says *not allowed to connect*, type the name exactly as it appears on the server. Everything about GeyserMC is outside our control. Do it **at your own risk**.

## What the server needs

Only these things have to be in place:

| Needed | Details |
|---|---|
| **Paper 26.3** | The plugin runs on Paper. |
| **A TCP port** | Open on the host. Used for login, friends, calls and groups. |
| **A UDP port** | Open on the host. Used for the voice. Can be a different number from the TCP port. |
| **The player's name** | The name typed in the app must be a name the server knows (see below). |

**You do NOT need:**
- a **premium** server: **cracked (offline-mode) servers work too**.
- the **whitelist**: it does **not** have to be turned on.

**How the name check works.** The app sends the player name and the plugin looks it up. If the whitelist is **on**, the name must be on the whitelist. If the whitelist is **off**, the name must belong to a player who has **joined the server at least once** (or is online right now). The plugin only matches names. It does not check passwords or accounts.

## Install the plugin (server)

**1. Upload the jar.** Copy `HorizonVoice-0.3.0.jar` into the server's `plugins` folder and start the server once. It creates `plugins/HorizonVoice/config.yml`.

**2. Choose two ports.** The plugin needs one **TCP** port and one **UDP** port. They can be different numbers.

| Port | Protocol | Used for |
|---|---|---|
| `tcp-port` | **TCP** | Login, friends, calls, groups |
| `udp-port` | **UDP** | The voice itself |

**3. Edit `config.yml`.** Example for a server whose IP is `203.0.113.10`:

```yaml
public-ip: "203.0.113.10"
tcp-port: 24454
udp-port: 24455
server-name: "My Server"
allow-second-device: false
```

**4. Open both ports on your host.** In the hosting panel (or firewall) add:

```
24454  TCP
24455  UDP
```

Many hosts need you to add an extra *allocation* or *port* first, then use that number in the config. If your host gives you only one port, use it for `tcp-port` and ask the host for a second one for `udp-port`.

**5. Restart and check.** Restart the server and run `/horizonvoice status`.

**6. Names.** The voice app logs in with the player's name. The server must know that name (see [What the server needs](#what-the-server-needs)). You do **not** have to turn the whitelist on.

## Install the app (phone)

1. Install the APK. Allow *install unknown apps* if Android asks.
2. Pick a language and allow the permissions on the one permissions screen (the *Allow everything* button walks through them).
3. Type your exact Minecraft username. You are asked for it once.
4. Choose **Server**, then enter the same values as in the config. Use the numeric IP and the two ports from your hosting panel; a name like `play.example.com` is not needed:

   | App field | Example |
   |---|---|
   | Server IP | `203.0.113.10` |
   | TCP port | `24454` |
   | UDP port | `24455` |

   (For a world on your Wi-Fi choose **World** instead, see [Server mode and World mode](#server-mode-and-world-mode).)

5. Press **Connect**. On Home, **Voice link (UDP)** turns **ON** when voice really reaches the server. If it stays off, the UDP port is not open.

## How to use

- **Friends:** type a username and press **Add**. They must add you too, then you can call.
- **Groups:** *New group* (optional password), or *Join* from the list of all groups. Enter the password if it has a lock. The same two actions are on the floating icon's panel, so you can do them from inside the game.
- **In a call:** next to each person use **Mute** or the **Volume** slider. Use the floating icon to mute or hang up without leaving the game.
- **Icon picture:** Home → *Floating icon* → *Choose picture*.

## Permissions

| Permission | Why |
|---|---|
| Microphone | Capture your voice |
| Internet | Reach the server |
| Notifications and foreground service | Keep the call alive in the background |
| Display over other apps | The floating icon (optional) |
| Wake lock, Wi-Fi lock | Stop the phone sleeping during a call |
| Wi-Fi multicast | Find a friend's World on the same Wi-Fi |
| Ignore battery optimisation | Stop Android closing the app while you play |

## Problems?

| Problem | Fix |
|---|---|
| *Cannot reach the server* | Check the IP and TCP port for typos; make sure the TCP port is open. |
| Connected, but no voice | **Voice link (UDP)** is off: open the UDP port on the host. |
| Not allowed to connect (`not_whitelisted`) | The server does not know that name. Check the spelling. With the whitelist on, add the player to it. With the whitelist off, the player must have joined the server at least once. |
| Icon does not show | Allow *Display over other apps* in Android settings. |
| App stops while gaming | Set the app's battery to *Unrestricted*. |

## Copyright and licence

Copyright © 2026 **exeHorizon423**. All rights reserved. Main developer: [exeHorizon423](https://github.com/exeHorizon423/horizon-Voice_Chat).

Free to **use** the official app and plugin. The code is public to **read**. It is **not open source**: recompiling, modifying or redistributing needs credit with the URL above and a statement that it was done without the developer's permission, or it is copyright infringement. Full terms in [LICENSE](LICENSE).

Minecraft is a trademark of Mojang AB. Not affiliated with Mojang or Microsoft.

---

> [!WARNING]
> ## ⚠️ USE AT YOUR OWN RISK
> **All rights reserved. Read the copyright.** Horizon Voice Chat is copyrighted by exeHorizon423 and is **not open source**. You may use the official app and plugin, and you may read the code. Copying, recompiling, modifying or redistributing it without following the [LICENSE](LICENSE) (credit, the project URL, and a statement that it was done without the developer's permission) is **copyright infringement**.
>
> The launchers listed above are **third-party projects**. We did not make them, we do not control them, and we have not reviewed their code or tested each one. Download and install any launcher or app **at your own risk**. We give no warranty and are not responsible for any damage, data loss, account problems or other issues.
