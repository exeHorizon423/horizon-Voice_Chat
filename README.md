<p align="center">
  <img src="docs/images/banner.png" alt="Horizon Voice Chat" width="100%">
</p>

<p align="center">
  <b>Call your friends from a phone app while you play. No proximity, no background noise, just voices.</b>
</p>

<p align="center">
  <img alt="Android 8.0+" src="https://img.shields.io/badge/Android-8.0%2B-6d28d9?style=for-the-badge&labelColor=0b1e2d">
  <img alt="Paper 26.3" src="https://img.shields.io/badge/Paper-26.3-6d28d9?style=for-the-badge&labelColor=0b1e2d">
  <img alt="Version 0.3.0" src="https://img.shields.io/badge/version-0.3.0-6d28d9?style=for-the-badge&labelColor=0b1e2d">
  <img alt="All rights reserved" src="https://img.shields.io/badge/licence-all%20rights%20reserved-6d28d9?style=for-the-badge&labelColor=0b1e2d">
</p>

---

## Contents

[What it is](#what-it-is) · [Screenshots](#screenshots) · [Features](#features) · [How it works](#how-it-works) · [Permissions](#permissions-the-app-asks-for) · [Requirements](#requirements) · [Setup](#setup) · [Using the app](#using-the-app) · [Voice quality](#voice-quality) · [Troubleshooting](#troubleshooting) · [Privacy and security](#privacy-and-security) · [Copyright and licence](#copyright-and-licence)

---

## What it is

**Horizon Voice Chat** lets players on a Minecraft server talk to each other **from their phones**, like a normal phone call. It does not depend on where you are in the game. Friends can call each other one-to-one or talk together in a group, while the game stays open and keeps its own sound.

It has two parts that work together:

| Part | Where it runs | What it does |
|---|---|---|
| **Android app** | On each player's phone | Records your voice, cleans it, sends it, and plays everyone else's voice. Shows a small floating icon over the game. |
| **Paper plugin** | On your Minecraft server | Checks the whitelist, keeps track of friends, calls and groups, and forwards voice between phones. It never decodes or stores audio. |

## Screenshots

<table>
  <tr>
    <td align="center"><img src="docs/images/screen-home.png" width="200"><br><sub><b>Home</b><br>connect, floating icon, status checks</sub></td>
    <td align="center"><img src="docs/images/screen-players.png" width="200"><br><sub><b>Players</b><br>who is on the server</sub></td>
    <td align="center"><img src="docs/images/screen-friends.png" width="200"><br><sub><b>Friends</b><br>add friends and call them</sub></td>
    <td align="center"><img src="docs/images/screen-groups.png" width="200"><br><sub><b>Groups</b><br>your groups and all groups on the server</sub></td>
  </tr>
</table>

## Features

**Calls**
- **One-to-one calls** between friends, with ringing, accept and decline.
- **Group calls** for up to 20 people. Everyone hears everyone, and several people can talk at once.
- **Passwords for groups.** The owner can set, change or remove a password. Anyone who knows it can join. Groups without a password are open to every player on the server.
- **All groups on this server:** browse every group, see how many people are in it and whether it is locked, and join it.

**During a call**
- You appear on top and everyone else below, like a real call. A ring lights up around whoever is speaking.
- **Mute any person** and **set their volume from 0% to 200%**, only for yourself. Your choices are remembered next time.
- Mute your own microphone, switch to speaker, hang up or leave.
- Game sound keeps playing: the app does not switch the phone into call mode.

**Floating icon**
- Stays over the game. Tap it to see who you are talking to, mute, hang up or open the app. Drag it anywhere, and it remembers where you left it.
- Colour shows the state: **green** connected, **red** not connected, **amber** connecting, **grey** muted, **bright green** while you speak.
- Choose **your own picture** for the icon, or go back to the microphone.

**Server and account**
- **Whitelist login.** Only players on the server's whitelist can connect.
- **Voice link check.** The Home screen shows whether voice (UDP) really reaches the server.
- **Three languages:** English, Hindi and Bengali.
- Runs as a background service with a notification, so Android keeps it alive while you play.

## How it works

```
 Phone A ── TCP: login, friends, calls, groups ──┐
                                                  ├──►  Paper plugin  ──┐
 Phone A ── UDP: encrypted voice ────────────────┘                      │
                                                                         ▼
                                              Phone B ◄── TCP and UDP ──┘
```

1. **Login (TCP).** The app connects to the plugin, sends your Minecraft username, and the plugin checks the whitelist. It then gives the phone a key for voice.
2. **Calls and groups (TCP).** Friends, calls, group rooms and passwords are handled over this connection.
3. **Voice (UDP).** Your phone encrypts each small voice packet and sends it to the server. The plugin passes it on to the other people in the call. For a group, the plugin tells each phone which speaker a packet belongs to, so each person can be muted or turned down separately.
4. **On the phone,** a voice engine written in Rust cleans your microphone, compresses it with Opus, and on the other side mixes the voices of all speakers with a small buffer to smooth out network jitter.

The plugin only **relays** voice. It does not decode, record or store it. The wire format is described in [docs/PROTOCOL.md](https://github.com/exeHorizon423/horizon-voice/blob/dev/docs/PROTOCOL.md).

## Permissions the app asks for

| Permission | Why it is needed |
|---|---|
| **Microphone** | To capture your voice. Nothing is recorded or kept; audio goes to the people in your call only. |
| **Internet** | To reach your server (TCP for control, UDP for voice). |
| **Notifications** | Android shows a notification while the background service runs. |
| **Foreground service (microphone)** | Lets the voice service keep using the microphone while the game is in front. |
| **Display over other apps** | Shows the floating icon above the game. Optional: voice works without it. |
| **Keep the CPU awake (wake lock)** | Stops the phone from sleeping in the middle of a call. |
| **Wi-Fi state and Wi-Fi lock** | Keeps the Wi-Fi connection steady during a call. |
| **Ignore battery optimisation** | Stops Android from closing the app while you play. Strongly recommended. |

The first-run screens walk you through each of these. Choosing a picture for the floating icon uses Android's own picker, so the app does not need access to your photos.

## Requirements

**Server**
- Paper **26.3** on Java 25
- One **TCP** port and one **UDP** port open on the host (in the hosting panel or firewall)
- Players on the server **whitelist**

**Phone**
- Android **8.0 or newer**
- A normal mobile or Wi-Fi connection

## Setup

### 1. On the server

1. Put `HorizonVoice-0.3.0.jar` into the server's `plugins` folder and start the server once.
2. Open `plugins/HorizonVoice/config.yml` and set:

   ```yaml
   public-ip: "your.server.ip"
   tcp-port: 24454        # control (login, calls, groups)
   udp-port: 24455        # voice
   server-name: "My Server"
   allow-second-device: false
   ```

3. In the hosting panel, **open or add both ports**: the `tcp-port` as TCP and the `udp-port` as UDP. Many hosts only give extra ports through an "allocations" or "network" page.
4. Restart the server. Run `/horizonvoice status` to check that the plugin is running.
5. Make sure each player who will use voice is on the whitelist.

### 2. On the phone

1. Install the APK. Android will ask you to allow installing apps from this source.
2. Pick your language and allow the permissions the first-run screens ask for.
3. Enter your server's **IP**, the **TCP port** and **UDP port** from the config, and your **exact Minecraft username**.
4. Press **Connect**. When it works the status shows *Connected*.
5. Check the **Is it really running?** card on Home. **Voice link (UDP)** should show **ON** once voice really reaches the server. If it stays off, the UDP port is not open on the host.

Updates from the same release line install on top of the old app, so settings stay.

## Using the app

**Friends.** On the **Friends** tab type a friend's username and press **Add**. The other person must add you too. When both of you have added each other, the call button turns on.

**One-to-one call.** Press the call button next to an online friend. They get a ringing screen with *Accept* and *Decline*.

**Groups.** On the **Groups** tab:
- **New group** to create one. Give it a name, optionally a password, and tick the players to add.
- **All groups on this server** lists every group. Press **Join**; if it is locked, enter the password.
- **My groups** lists yours. Press **Start call** or **Join call**, add people, leave, or (if you are the owner) set a password or delete the group.
- When someone starts a call in a group you are in, a banner appears with a **Join** button.

**In a call.** You are at the top, the others are below. Next to each person you can **Mute** them or drag the **Volume** slider. At the bottom: mute yourself, speaker, and hang up or leave.

**Floating icon.** Tap it to open a small panel with the current call, a mute button, and *Open app*. To change its picture, go to **Home**, find the **Floating icon** card and press **Choose picture**. **Use microphone** brings back the default.

## Voice quality

Only human voice is meant to get through:

- **Noise suppression** (RNNoise) removes steady background noise.
- A **speech gate** opens for voice and closes for room noise and silence.
- **Automatic gain** keeps quiet and loud speakers at a steady level.
- **Opus**, tuned for voice at 24 kbps, with built-in recovery for lost packets.

Quality depends on the phone's microphone and the network. A headset or earbuds with a microphone gives the cleanest result.

## Troubleshooting

| What you see | What to check |
|---|---|
| **Cannot reach the server** | The IP or the TCP port is wrong (check for typos), the server is off, or the TCP port is not open on the host. |
| **Connected, but nobody hears anything** | **Voice link (UDP)** on Home is off. Open the **UDP** port on the host, and make sure the app's UDP port matches the config. |
| **Not on the whitelist** | Add the player to the server whitelist and try again. |
| **Name already connected** | The same player is logged in from another phone. Close it there, or enable `allow-second-device` in the config. |
| **Icon not showing** | Turn on **Display over other apps** for the app in Android settings. |
| **App stops while gaming** | Allow the app to run in the background and set battery to *Unrestricted* or *No restrictions*. |
| **Play Protect scan on install** | The app is not on the Play Store. Choose to install anyway. Updates signed with the same key install over the old version. |
| **Wrong group password** | Passwords are case-sensitive. After 5 wrong tries in a minute you must wait a little before trying again. |

## Privacy and security

- Voice is **encrypted** (ChaCha20-Poly1305) between the phone and the server.
- The plugin **relays** voice only. It does not record, decode or store it.
- Only **whitelisted** players can log in.
- Group passwords are **never stored in plain text**; the server keeps a salted hash.
- The app keeps your server address, name, language and your per-person mute and volume choices on the phone.

## Copyright and licence

Copyright © 2026 exeHorizon423. **All rights reserved.** Main developer: [exeHorizon423](https://github.com/exeHorizon423/horizon-voice).

This repository is public so the code can be read. It is **not open source**.

- **Using the official app and plugin:** free, no permission needed.
- **Reading the code:** allowed.
- **Recompiling, modifying or redistributing:** only if your project's README credits the main developer, includes the URL above, states that it was done **without his permission** and is unofficial, and keeps the licence text. Without all of that it is copyright infringement.

See [LICENSE](LICENSE) for the full terms. Minecraft is a trademark of Mojang AB. Horizon Voice Chat is not affiliated with or endorsed by Mojang or Microsoft.
