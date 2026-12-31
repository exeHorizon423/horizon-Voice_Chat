# Horizon Voice Chat

Voice chat for Minecraft servers that works **without proximity**: friends call each other one-to-one or in groups from a phone app while the game is open, like a normal phone call.

> **All rights reserved.** The code is public to read and the app is free to use, but this is not open source. Rebuilding it requires credit. See [Copyright and licence](#copyright-and-licence).

---

## What it is

Horizon Voice Chat has two parts:

| Part | What it does |
|---|---|
| **Android app** | Runs in the background next to the game, with a floating status icon. Captures your voice, cleans it, and plays other people's voices. |
| **Paper plugin** | Runs on your Minecraft server. Handles login (whitelist), friends, calls and groups, and forwards voice packets between phones. It never decodes audio. |

Built for Paper 26.3. Voice quality is tuned for **voice only**: noise suppression, a speech gate, automatic gain and Opus at 24 kbps.

## Features

- **1:1 calls** between friends, with ringing, accept and decline.
- **Group voice rooms** with up to 20 members, including a **password** option and a server-wide list of groups to join.
- **Call screen like a real call:** you on top, everyone else below, with a speaking indicator for each person.
- **Per-person controls:** mute any person and set their volume from 0% to 200%. Your choices are remembered.
- **Floating icon** over the game: green when connected, red when not, amber while connecting, grey when muted. Tap it to see who you are talking to, mute, or hang up. Drag it anywhere, or use your own picture.
- **Whitelist login:** only players on the server's whitelist can connect.
- **Encrypted voice:** ChaCha20-Poly1305 on every voice packet.
- **Languages:** English, Hindi and Bengali.
- Keeps working in the background (foreground service) while you play.

## How it works

```
 Phone A ──TCP (control)──┐                    ┌──TCP (control)── Phone B
 Phone A ──UDP (voice)────┼──►  Paper plugin ──┼──UDP (voice)───► Phone B
                          └── login, calls,    └──
                              groups, relay
```

- **Control** uses TCP: login, players, friends, calls and groups.
- **Voice** uses UDP, encrypted, with a small jitter buffer on the phone.
- The audio engine is written in Rust and runs on the phone through JNI.

The wire format is documented in [docs/PROTOCOL.md](docs/PROTOCOL.md).

## Requirements

**Server**
- Paper 26.3 with Java 25
- Two open ports on the host: one **TCP** (control) and one **UDP** (voice). Both must be forwarded or allowed by the hosting panel or firewall.
- Players must be on the server whitelist.

**Phone**
- Android 8.0 or newer
- Permissions: microphone, notifications, display over other apps (floating icon). Excluding the app from battery optimisation is recommended so Android does not stop it while you play.

## Setup

### 1. Server

1. Put `HorizonVoice-<version>.jar` in the server's `plugins` folder and start the server once.
2. Edit `plugins/HorizonVoice/config.yml`:

   ```yaml
   public-host: ""        # optional: play.example.com or an IP; empty = the address players joined with
   udp-port: auto         # auto = the Minecraft server port, or the UDP port your host gave you
   server-name: "My Server"
   allow-second-device: false
   ```

3. Open **both ports** (TCP for `tcp-port`, UDP for `udp-port`) in the hosting panel.
4. Restart the server. `/horizonvoice status` shows whether the plugin is running.

### 2. Phone

1. Install the APK (allow "install unknown apps" when asked).
2. Choose a language, grant the permissions the app asks for.
3. Enter the server IP, the TCP and UDP ports, and your **exact Minecraft username**.
4. Tap **Connect**. The Home screen has a **Voice link (UDP)** row that turns on once voice packets really reach the server.

Updates install over the old version as long as they come from the same signing key.

## Using it

- **Players** tab: who is online.
- **Friends** tab: add a friend by name; once both of you have added each other you can call.
- **Groups** tab: create a group (optionally with a password), add people, or join one from the server-wide list.
- During a call, use the buttons on screen or tap the floating icon.

## Troubleshooting

| Symptom | What to check |
|---|---|
| "Cannot reach the server" | Wrong IP or port, server offline, or the TCP port is not open. Check the exact address for typos. |
| Connects, but no voice | The **Voice link (UDP)** row is off: the UDP port is not open on the host. |
| "Not whitelisted" | Add the player to the server whitelist. |
| Install error or Play Protect scan | Allow installing from this source. Updates signed with the same key install over the old app. |

## Project layout

```
android/   Android app (Kotlin, Jetpack Compose)
core/      Voice engine (Rust: noise suppression, speech gate, Opus, jitter buffer, mixer)
plugin/    Paper plugin and its server-independent core (Java)
docs/      Protocol description
tools/     Test tooling
```

## Quality checks

Every change is built and tested automatically: the Rust engine, the plugin core, the Android unit tests, and an end-to-end run against a real Paper server in which simulated phones log in, call, form groups, talk and mute each other. Behaviour on real phones and hosting networks (UI, floating icon, port forwarding) is checked by hand.

## Copyright and licence

Copyright © 2026 exeHorizon423. **All rights reserved.** Main developer: [exeHorizon423](https://github.com/exeHorizon423/horizon-voice). One licence covers everything: see [LICENSE](LICENSE).

In short:

- **Using the official app and plugin:** free, no permission needed.
- **Reading the code:** allowed.
- **Recompiling, modifying or redistributing:** only if your project's README credits the main developer, includes the URL above, says that it was done **without his permission** and is unofficial, and keeps the licence. Without all of that it is copyright infringement.

This is not an open-source licence. Minecraft is a trademark of Mojang AB. Horizon Voice Chat is not affiliated with or endorsed by Mojang or Microsoft.
