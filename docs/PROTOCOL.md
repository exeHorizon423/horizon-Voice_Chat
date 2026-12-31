# Horizon Voice protocol v2

Target game version: Minecraft 26.3 (Paper). Three parts talk to each other:

```
Phone app (Kotlin UI + Rust core)  <-- one UDP port: control + voice -->  Paper plugin (Java)
```

The server only relays. It never decodes audio. **There is no TCP.** Login, friends, calls and groups
run over a small reliable stream on the same UDP port as the voice.

## Ports

`plugins/HorizonVoice/config.yml`:

```yaml
public-host: ""          # optional name or IP shown to players (empty = the address they joined with)
udp-port: auto           # auto = Minecraft server port, or a number (must be open as UDP on the host)
server-name: "My Server"
```

The app asks for `ip` and the UDP `port`. An old `tcp-port` key in a config is ignored.

## Login (plaintext datagram)

Phone to server: byte `2` then a JSON object
`{"t":"hello","name":..,"proto":2,"device":..,"nonce":..}` (nonce: up to 32 characters chosen by the phone).
Server to phone, same format: `welcome` (`server`, `session` u32, `key` base64 32 bytes, `udp_port`, `nonce`) or
`error` (`code`, `msg`, `nonce`; codes `not_whitelisted`, `name_in_use`, `bad_frame`, `bad_proto`, `busy`).
The phone repeats the hello every second until it gets an answer with its nonce. A repeated hello with the same
nonce gets the same welcome again (no second session). Anything that is not a valid hello gets no answer, and an
address that sends more than 40 hellos in 10 s is ignored. The key travels unencrypted, as it did over TCP in
protocol 1; encryption protects everything after login, not the login itself.

## Control channel (reliable stream)

After the welcome, every packet is a normal encrypted packet (see Voice channel) with **bit 63 of the counter set**
(control counters and voice counters are separate numbering spaces, each with its own replay window). The
plaintext kinds on this channel:

| kind | plaintext | meaning |
|---|---|---|
| 3 | `u64 offset` + data (at most 1000 bytes) | stream segment |
| 4 | `u64 next` | ack: the first byte the receiver still misses |
| 5 | empty | the session is over (either direction); the server frees the name |

Each direction is one byte stream. Sender: at most 32 segments (32000 bytes) in flight; when the oldest
unacknowledged byte is 300 ms old, send everything from there again (go-back-N); give up after 15 s without
progress. Receiver: keep out-of-order segments (up to 128), deliver in order, answer every segment with an ack.
The control channel keeps its own source address: the app uses a separate socket for it, so the server remembers
one address for control and one for voice per session.

The bytes of the stream are frames: `u32 big-endian length` + UTF-8 JSON object, as in protocol 1.

Frames: `u32 big-endian length` + UTF-8 JSON object. Max frame 16 KiB. Every object has `"t"` (type).

Client to server:

| t | fields | meaning |
|---|---|---|
| `hello` | (see Login, not sent inside the stream) | log in as a player name |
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
- The server ends a session that sends no packet at all (control or voice) for 60 s. The app pings every 8 s.
- Control packets are rate limited separately from voice (60 per second, burst 120).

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
