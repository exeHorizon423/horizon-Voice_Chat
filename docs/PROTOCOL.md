# Horizon Voice protocol v1

Target game version: Minecraft 26.3 (Paper). Three parts talk to each other:

```
Phone app (Kotlin UI + Rust core)  <-- TCP control + UDP voice -->  Paper plugin (Java)
```

The server only relays. It never decodes audio.

## Ports

`plugins/HorizonVoice/config.yml`:

```yaml
public-ip: "0.0.0.0"     # address players type into the app
tcp-port: 24454          # control channel
udp-port: 24455          # voice channel (must be open on the host)
server-name: "My Server"
```

The app asks for `ip`, `tcp-port` and `udp-port` (UDP defaults to TCP + 1).

## Control channel (TCP)

Frames: `u32 big-endian length` + UTF-8 JSON object. Max frame 16 KiB. Every object has `"t"` (type).

Client to server:

| t | fields | meaning |
|---|---|---|
| `hello` | `name`, `proto`:1, `device` | log in as a player name |
| `players` | | ask for the player list |
| `friend_add` | `name` | ask `name` to become a friend |
| `friend_accept` | `name` | accept a request |
| `friend_remove` | `name` | |
| `call_start` | `name` | call a friend |
| `call_accept` / `call_decline` / `call_end` | `name` | |
| `ping` | `n` | keep-alive |

Server to client:

| t | fields |
|---|---|
| `welcome` | `server`, `session` (u32), `key` (base64, 32 bytes), `udp_port` |
| `error` | `code`, `msg` (`not_whitelisted`, `name_in_use`, `bad_frame`, `unknown_player`, `not_friends`) |
| `players` | `list`: `[{name, online, in_game}]` |
| `friend_state` | `friends`: `[{name, online}]`, `incoming`: `[name]`, `outgoing`: `[name]` |
| `friend_result` | `name`, `ok`, `msg` (e.g. "Existing successful") |
| `call_incoming` | `name` |
| `call_state` | `name`, `state` (`ringing`/`active`/`ended`/`declined`) |
| `pong` | `n` |

Rules:
- `hello` is accepted only if `name` is whitelisted (Paper whitelist). Names are matched case-insensitively. No other identity check is made (a deliberate choice of the server owner).
- One live session per name. A second `hello` for the same name from another device replaces the first only when `device` differs and the owner enables `allow-second-device`; otherwise `name_in_use`.
- Friends are mutual: both sides must `friend_add` each other (or one adds, the other accepts). `friend_add` checks in real time that the name is a whitelisted player.
- A call is only possible between two friends. Calls are 1:1 in v1.
- The server closes a connection that sends no frame for 60 s.

## Voice channel (UDP)

One datagram = one packet. Header is 13 bytes, then ciphertext.

```
u8   version = 1
u32  session      (from welcome)
u64  counter      (per session, increases by 1 per packet)
...  AEAD ciphertext + 16-byte tag
```

- Cipher: ChaCha20-Poly1305. Key = `key` from `welcome`. Nonce = 4-byte direction prefix (`0` phone to server, `1` server to phone) + `counter` (8 bytes, big-endian). Both directions share one key, so the prefix keeps the two counters from ever repeating a nonce. Associated data = the 13-byte header.
- Plaintext: `u8 kind` + payload.
  - `kind 0` voice: `u32 timestamp` (48 kHz samples, wraps) + Opus frame (20 ms). Empty Opus frame is not sent; silence is simply not sent (DTX).
  - `kind 1` keep-alive: empty. Sent every 5 s so the server learns the phone's current address (NAT, Wi-Fi to mobile data switch).
- The server finds the session by `session`, decrypts with that session's key, checks `counter` is greater than the highest seen (replay protection; a window of 64 allows mild reordering), and updates the session's UDP address.
- Relay: the server re-encrypts the plaintext for the other party of the active call with the receiver's key and its own per-receiver counter. The plaintext of a voice packet carries no sender field in v1 because calls are 1:1.
- Limits: packet <= 1200 bytes, at most 100 packets per second per session. Excess is dropped silently.

## Audio on the phone

Capture 48 kHz mono, 20 ms frames (960 samples). Order of processing:

1. Android `VOICE_COMMUNICATION` source (hardware AEC/NS when the phone has it).
2. RNNoise (`nnnoiseless`) noise suppression.
3. Voice activity detection with hangover (about 200 ms) and pre-roll (about 60 ms).
4. AGC to a fixed target level.
5. Opus encode: VOIP application, 24 kbps start, in-band FEC on, DTX on, adaptive between 12 and 32 kbps from observed packet loss.

Playback: adaptive jitter buffer (40 to 200 ms), Opus PLC for lost frames, FEC recovery when the next frame arrives.

## Android process model

- `VoiceService`: foreground service, type `microphone`, owns the Rust core, the wake lock and the Wi-Fi lock.
- UI (Activities) talks to the service over a bound binder. Closing the UI or opening the game does not stop the service.
- The service starts only after the user taps Connect (Android 14 rule: a microphone foreground service cannot be started from the background).


## Version 0.2 additions (backward compatible: proto stays 1)

### UDP
- **Keep-alive echo.** The server answers every phone keep-alive (kind 1) with a kind 1 packet. A phone that
  has received any server packet in the last 12 s knows UDP works in both directions (`udp_ok` in the app).
- **Kind 2, server to phone only (group rooms).** Plaintext = `2`, one slot byte (which speaker), `u32` timestamp
  @48 kHz, Opus. The slot identifies the speaker inside the room so each phone keeps one jitter buffer and
  decoder per speaker and mixes them. 1:1 calls still use kind 0 (a single speaker).

### Control: groups
A group is a saved set of players (max 20 members, 20 groups per player). Any whitelisted player can be added;
friendship is not required. Groups are saved in `groups.txt` next to `friends.txt`.

Phone to server: `group_create{name,members[]}`, `group_add{id,name}` (any member), `group_remove{id,name}` and
`group_delete{id}` (owner only), `group_leave{id}`, `group_join{id}` (enter the live voice room),
`group_call_leave`.

Server to phone:
- `group_state{groups:[{id,name,owner,members:[{name,online}],live:[names in the room]}]}` after login and on any change.
- `group_result{id,ok,msg}` answer to a group request.
- `group_ring{id,name,from}` to online members who are not in a call when the first person joins an empty room.
- `room_state{id,name,members[]}` to everyone in the room whenever someone joins or leaves; `room_left{id}` to the leaver.

A phone is in at most one of: a 1:1 call, or a group room (`busy` otherwise). Joining a room needs no ringing:
everyone in the room hears everyone else.

## v0.3 additions

- `group_create` accepts an optional `password` (max 32 chars). Passwords are stored salted and hashed (`saltHex:hashHex`) and never sent back. `group_state` items carry `locked`.
- `group_list` (client) → `group_directory` `{groups:[{id,name,owner,count,locked,live}]}`: every group on the server.
- `group_enter {id,password}`: join a group as a member. A locked group needs the right password; 5 wrong tries per connection per minute, then "Too many wrong passwords". Answered with `group_result`, then `group_state`.
- `group_set_password {id,password}`: owner only; an empty password removes it.
- `room_state` carries `slots:[{name,slot}]`, the speaker number each person has in kind-2 voice packets. The phone uses it for a per-person mute and volume (`set_speaker(slot, muted, gain)` in the engine, 0..2). Slot 255 is the other side of a 1:1 call.
- Engine stats add `talking:[slot,...]`: speakers heard in the last 400 ms.

## v0.4 additions: Google sign-in (optional)

When `firebase-project-id` is set in the plugin config, `hello` must carry `id_token`: the Firebase Authentication ID token of the signed-in Google account. The server checks it itself (RS256 signature against Google's public certificates, `aud` = project id, `iss` = `https://securetoken.google.com/<project id>`, not expired) and then binds the account to the player name: one Google account owns one name and one name belongs to one account; the first account to sign in with a name keeps it until an admin runs `/horizonvoice unlink <name>`.

New error codes (the connection is closed): `google_required` (no token), `bad_token` (token not valid), `name_taken` (the name belongs to another account), `account_has_name` (this account already owns another name; `msg` is that name).
