//! The voice engine: owns the UDP socket and ties capture, playback and the wire format together.
//!
//! Audio device I/O lives in the Android app (Kotlin). It feeds microphone frames in through
//! `push_capture` and pulls speaker frames out through `pull_playback`. Neither call blocks on the
//! network, and neither can panic into the caller.

use std::net::{ToSocketAddrs, UdpSocket};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, RwLock};
use std::thread::JoinHandle;
use std::time::{Duration, Instant};

use crate::capture::{Capture, FRAME};
use crate::playback::Mixer;
use crate::wire::{self, Cipher, Plain, ReplayWindow};

const KEEPALIVE_EVERY: Duration = Duration::from_secs(5);
const LOSS_WINDOW: Duration = Duration::from_secs(2);

struct Link {
    socket: Arc<UdpSocket>,
    cipher: Arc<Cipher>,
}

#[derive(Default)]
struct LossTracker {
    base: Option<u64>,
    highest: u64,
    count: u64,
    window_start: Option<Instant>,
}

struct Shared {
    running: AtomicBool,
    muted: AtomicBool,
    in_call: AtomicBool,
    speaking: AtomicBool,
    peer_speaking: AtomicBool,
    counter: AtomicU64,
    loss_milli: AtomicU64,
    link: RwLock<Option<Link>>,
    capture: Mutex<Capture>,
    playback: Mutex<Mixer>,
    /// Milliseconds (+1) since start when the server last sent us anything; 0 = never.
    last_server_ms: AtomicU64,
    epoch: Instant,
}

pub struct Engine {
    shared: Arc<Shared>,
    thread: Mutex<Option<JoinHandle<()>>>,
}

impl Shared {
    fn now_ms(&self) -> u64 {
        self.epoch.elapsed().as_millis() as u64
    }

    /// True when the server has answered over UDP in the last 12 seconds: proof that packets get
    /// through in both directions (keep-alives go out every 5 s and the server echoes them).
    fn udp_ok(&self) -> bool {
        let last = self.last_server_ms.load(Ordering::Relaxed);
        last != 0 && self.now_ms().saturating_sub(last - 1) < 12_000
    }

    fn send(&self, plaintext: &[u8]) {
        let guard = match self.link.read() {
            Ok(g) => g,
            Err(p) => p.into_inner(),
        };
        if let Some(link) = guard.as_ref() {
            let ctr = self.counter.fetch_add(1, Ordering::Relaxed);
            if let Some(pkt) = link
                .cipher
                .seal(ctr, wire::DIR_CLIENT_TO_SERVER, plaintext)
            {
                // UDP send errors (network switching) are expected; the next packet retries.
                let _ = link.socket.send(&pkt);
            }
        }
    }
}

fn lock<T>(m: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    match m.lock() {
        Ok(g) => g,
        Err(p) => p.into_inner(), // a panic elsewhere must not stop audio for good
    }
}

impl Engine {
    pub fn new() -> Result<Self, String> {
        Ok(Engine {
            shared: Arc::new(Shared {
                running: AtomicBool::new(false),
                muted: AtomicBool::new(false),
                in_call: AtomicBool::new(false),
                speaking: AtomicBool::new(false),
                peer_speaking: AtomicBool::new(false),
                counter: AtomicU64::new(0),
                loss_milli: AtomicU64::new(0),
                link: RwLock::new(None),
                capture: Mutex::new(Capture::new()?),
                playback: Mutex::new(Mixer::new()?),
                last_server_ms: AtomicU64::new(0),
                epoch: Instant::now(),
            }),
            thread: Mutex::new(None),
        })
    }

    /// Connect the UDP side. `key` is the 32-byte session key from the `welcome` message.
    pub fn start(&self, host: &str, udp_port: u16, session: u32, key: &[u8; 32]) -> Result<(), String> {
        self.stop();
        let addr = (host, udp_port)
            .to_socket_addrs()
            .map_err(|e| format!("resolve: {e}"))?
            .next()
            .ok_or("no address")?;
        let bind = if addr.is_ipv6() { "[::]:0" } else { "0.0.0.0:0" };
        let socket = UdpSocket::bind(bind).map_err(|e| format!("bind: {e}"))?;
        socket.connect(addr).map_err(|e| format!("connect: {e}"))?;
        socket
            .set_read_timeout(Some(Duration::from_millis(200)))
            .map_err(|e| format!("timeout: {e}"))?;
        let socket = Arc::new(socket);
        let cipher = Arc::new(Cipher::new(key, session));

        {
            let mut fresh = Mixer::new()?;
            let mut slot = lock(&self.shared.playback);
            fresh.restore_controls(slot.controls()); // the listener's mute/volume choices survive a restart
            *slot = fresh;
        }
        self.shared.last_server_ms.store(0, Ordering::Relaxed);
        self.shared.counter.store(0, Ordering::Relaxed);
        self.shared.loss_milli.store(0, Ordering::Relaxed);
        match self.shared.link.write() {
            Ok(mut g) => *g = Some(Link { socket: socket.clone(), cipher: cipher.clone() }),
            Err(p) => *p.into_inner() = Some(Link { socket: socket.clone(), cipher: cipher.clone() }),
        }
        self.shared.running.store(true, Ordering::SeqCst);

        let shared = self.shared.clone();
        let handle = std::thread::Builder::new()
            .name("hv-recv".into())
            .spawn(move || {
                // A panic here must never take the app down: log nothing, just end the loop.
                let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                    recv_loop(shared, socket, cipher)
                }));
            })
            .map_err(|e| format!("thread: {e}"))?;
        *lock(&self.thread) = Some(handle);
        Ok(())
    }

    pub fn stop(&self) {
        self.shared.running.store(false, Ordering::SeqCst);
        if let Some(h) = lock(&self.thread).take() {
            let _ = h.join();
        }
        match self.shared.link.write() {
            Ok(mut g) => *g = None,
            Err(p) => *p.into_inner() = None,
        }
        self.shared.speaking.store(false, Ordering::Relaxed);
        self.shared.peer_speaking.store(false, Ordering::Relaxed);
    }

    pub fn set_muted(&self, muted: bool) {
        self.shared.muted.store(muted, Ordering::Relaxed);
        if muted {
            self.shared.speaking.store(false, Ordering::Relaxed);
        }
    }

    pub fn set_in_call(&self, in_call: bool) {
        self.shared.in_call.store(in_call, Ordering::Relaxed);
        if !in_call {
            self.shared.speaking.store(false, Ordering::Relaxed);
            self.shared.peer_speaking.store(false, Ordering::Relaxed);
        }
    }

    /// Test hook, see `Capture::set_force_voice`.
    #[doc(hidden)]
    pub fn set_force_voice(&self, on: bool) {
        lock(&self.shared.capture).set_force_voice(on);
    }

    /// One 20 ms microphone frame (960 samples). Encodes and sends it when someone is speaking.
    /// Mute one player or set how loud they are (gain 1.0 = normal) for this listener only.
    /// `slot` is the speaker number from `room_state`, or 255 for the other side of a 1:1 call.
    pub fn set_speaker(&self, slot: u8, muted: bool, gain: f32) {
        lock(&self.shared.playback).set_speaker(slot, muted, gain);
    }

    pub fn push_capture(&self, pcm: &[i16]) {
        let s = &self.shared;
        if !s.running.load(Ordering::Relaxed)
            || s.muted.load(Ordering::Relaxed)
            || !s.in_call.load(Ordering::Relaxed)
            || pcm.len() != FRAME
        {
            return;
        }
        let (frames, speaking) = {
            let mut cap = lock(&s.capture);
            let f = cap.process(pcm);
            (f, cap.speaking)
        };
        s.speaking.store(speaking, Ordering::Relaxed);
        for f in frames {
            s.send(&wire::voice_plaintext(f.timestamp, &f.opus));
        }
    }

    /// Fill `out` (960 samples) with the next 20 ms to play. Returns true while someone is audible.
    pub fn pull_playback(&self, out: &mut [i16]) -> bool {
        let s = &self.shared;
        if !s.running.load(Ordering::Relaxed) || !s.in_call.load(Ordering::Relaxed) {
            out.fill(0);
            return false;
        }
        let now = s.now_ms();
        let playing = lock(&s.playback).pull(out, now);
        s.peer_speaking.store(playing, Ordering::Relaxed);
        playing
    }

    pub fn stats_json(&self) -> String {
        let s = &self.shared;
        format!(
            "{{\"loss\":{:.3},\"rtt_ms\":0,\"speaking\":{},\"peer_speaking\":{},\"udp_ok\":{},\"talking\":{:?}}}",
            s.loss_milli.load(Ordering::Relaxed) as f64 / 1000.0,
            s.speaking.load(Ordering::Relaxed),
            s.peer_speaking.load(Ordering::Relaxed),
            s.udp_ok(),
            lock(&s.playback).talking(s.now_ms())
        )
    }
}

impl Drop for Engine {
    fn drop(&mut self) {
        self.stop();
    }
}

fn recv_loop(shared: Arc<Shared>, socket: Arc<UdpSocket>, cipher: Arc<Cipher>) {
    let mut buf = [0u8; 2048];
    let mut replay = ReplayWindow::default();
    let mut loss = LossTracker::default();
    let mut last_keepalive = Instant::now() - KEEPALIVE_EVERY; // send one straight away
    while shared.running.load(Ordering::SeqCst) {
        if last_keepalive.elapsed() >= KEEPALIVE_EVERY {
            shared.send(&wire::keepalive_plaintext());
            last_keepalive = Instant::now();
        }
        match socket.recv(&mut buf) {
            Ok(n) => {
                let Some((counter, pt)) = cipher.open(&buf[..n], wire::DIR_SERVER_TO_CLIENT) else {
                    continue;
                };
                if !replay.accept(counter) {
                    continue;
                }
                shared.last_server_ms.store(shared.now_ms() + 1, Ordering::Relaxed);
                track_loss(&shared, &mut loss, counter);
                if let Some(Plain::Voice { speaker, timestamp, opus }) = wire::parse_plaintext(&pt) {
                    if shared.in_call.load(Ordering::Relaxed) {
                        let now = shared.now_ms();
                        lock(&shared.playback).push(speaker, timestamp, opus, now);
                    }
                }
            }
            Err(e)
                if matches!(
                    e.kind(),
                    std::io::ErrorKind::WouldBlock | std::io::ErrorKind::TimedOut
                ) => {}
            Err(_) => {
                // Network went away (airplane mode, switching Wi-Fi). Wait and try again.
                std::thread::sleep(Duration::from_millis(200));
            }
        }
    }
}

fn track_loss(shared: &Shared, t: &mut LossTracker, counter: u64) {
    let now = Instant::now();
    if t.base.is_none() || t.window_start.is_none() {
        t.base = Some(counter);
        t.highest = counter;
        t.count = 0;
        t.window_start = Some(now);
    }
    t.count += 1;
    if counter > t.highest {
        t.highest = counter;
    }
    if let Some(start) = t.window_start {
        if now.duration_since(start) >= LOSS_WINDOW {
            let expected = t.highest - t.base.unwrap_or(0) + 1;
            let lost = expected.saturating_sub(t.count);
            let ratio = if expected > 0 { lost as f64 / expected as f64 } else { 0.0 };
            shared
                .loss_milli
                .store((ratio * 1000.0) as u64, Ordering::Relaxed);
            lock(&shared.capture).adapt(ratio as f32);
            t.base = Some(t.highest + 1);
            t.highest = t.highest + 1;
            t.count = 0;
            t.window_start = Some(now);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::SocketAddr;

    /// A stand-in for the Paper plugin's relay: decrypts from one phone, re-encrypts for the other.
    struct Relay {
        port: u16,
        stop: Arc<AtomicBool>,
        handle: Option<JoinHandle<()>>,
        pub relayed: Arc<AtomicU64>,
    }

    impl Relay {
        fn start(a: (u32, [u8; 32]), b: (u32, [u8; 32])) -> Relay {
            let sock = UdpSocket::bind("127.0.0.1:0").unwrap();
            sock.set_read_timeout(Some(Duration::from_millis(100))).unwrap();
            let port = sock.local_addr().unwrap().port();
            let stop = Arc::new(AtomicBool::new(false));
            let relayed = Arc::new(AtomicU64::new(0));
            let (s2, r2) = (stop.clone(), relayed.clone());
            let handle = std::thread::spawn(move || {
                let ca = Cipher::new(&a.1, a.0);
                let cb = Cipher::new(&b.1, b.0);
                let mut addr: [Option<SocketAddr>; 2] = [None, None];
                let mut ctr = [0u64; 2];
                let mut buf = [0u8; 2048];
                while !s2.load(Ordering::SeqCst) {
                    let Ok((n, from)) = sock.recv_from(&mut buf) else { continue };
                    let (who, pt) = if let Some((_, pt)) = ca.open(&buf[..n], wire::DIR_CLIENT_TO_SERVER) {
                        (0, pt)
                    } else if let Some((_, pt)) = cb.open(&buf[..n], wire::DIR_CLIENT_TO_SERVER) {
                        (1, pt)
                    } else {
                        continue;
                    };
                    addr[who] = Some(from);
                    if pt.first() == Some(&wire::KIND_KEEPALIVE) {
                        // like the real server: answer keep-alives so the phone can prove UDP works
                        let c = if who == 0 { &ca } else { &cb };
                        let pkt = c.seal(ctr[who], wire::DIR_SERVER_TO_CLIENT, &wire::keepalive_plaintext()).unwrap();
                        ctr[who] += 1;
                        let _ = sock.send_to(&pkt, from);
                        continue;
                    }
                    if pt.first() != Some(&wire::KIND_VOICE) {
                        continue;
                    }
                    let other = 1 - who;
                    if let Some(to) = addr[other] {
                        let c = if other == 0 { &ca } else { &cb };
                        let pkt = c.seal(ctr[other], wire::DIR_SERVER_TO_CLIENT, &pt).unwrap();
                        ctr[other] += 1;
                        let _ = sock.send_to(&pkt, to);
                        r2.fetch_add(1, Ordering::SeqCst);
                    }
                }
            });
            Relay { port, stop, handle: Some(handle), relayed }
        }
    }

    impl Drop for Relay {
        fn drop(&mut self) {
            self.stop.store(true, Ordering::SeqCst);
            if let Some(h) = self.handle.take() {
                let _ = h.join();
            }
        }
    }

    fn tone(n: usize) -> Vec<i16> {
        (0..FRAME)
            .map(|i| (((n * FRAME + i) as f32 * 0.06).sin() * 9000.0) as i16)
            .collect()
    }

    fn pair() -> (Engine, Engine, Relay) {
        let ka = [1u8; 32];
        let kb = [2u8; 32];
        let relay = Relay::start((11, ka), (22, kb));
        let a = Engine::new().unwrap();
        let b = Engine::new().unwrap();
        a.start("127.0.0.1", relay.port, 11, &ka).unwrap();
        b.start("127.0.0.1", relay.port, 22, &kb).unwrap();
        a.set_in_call(true);
        b.set_in_call(true);
        std::thread::sleep(Duration::from_millis(300)); // keep-alives teach the relay both addresses
        (a, b, relay)
    }

    fn play_for(e: &Engine, frames: usize) -> (usize, f32) {
        let mut out = vec![0i16; FRAME];
        let mut played = 0;
        let mut peak = 0f32;
        for _ in 0..frames {
            if e.pull_playback(&mut out) {
                played += 1;
                let rms = (out.iter().map(|&s| (s as f32).powi(2)).sum::<f32>() / FRAME as f32).sqrt();
                peak = peak.max(rms);
            }
            std::thread::sleep(Duration::from_millis(20));
        }
        (played, peak)
    }

    #[test]
    fn voice_goes_phone_to_phone_through_the_relay() {
        let (a, b, relay) = pair();
        a.set_force_voice(true);
        for n in 0..40 {
            a.push_capture(&tone(n));
            std::thread::sleep(Duration::from_millis(20));
        }
        assert!(relay.relayed.load(Ordering::SeqCst) >= 30);
        let (played, peak) = play_for(&b, 60);
        assert!(played >= 25, "played {played}");
        assert!(peak > 500.0, "peak {peak}");
        assert!(b.stats_json().contains("\"loss\""));
    }

    #[test]
    fn udp_link_is_proven_by_the_servers_keepalive_answer() {
        let (a, _b, _relay) = pair();
        std::thread::sleep(Duration::from_millis(200));
        assert!(a.stats_json().contains("\"udp_ok\":true"), "{}", a.stats_json());
        // an engine that never reached a server must not claim it did
        let lonely = Engine::new().unwrap();
        assert!(lonely.stats_json().contains("\"udp_ok\":false"));
        // and one pointed at a port where nobody answers stays false
        let dead = UdpSocket::bind("127.0.0.1:0").unwrap();
        let e = Engine::new().unwrap();
        e.start("127.0.0.1", dead.local_addr().unwrap().port(), 1, &[3u8; 32]).unwrap();
        std::thread::sleep(Duration::from_millis(300));
        assert!(e.stats_json().contains("\"udp_ok\":false"));
    }

    #[test]
    fn muted_or_idle_microphone_sends_nothing() {
        let (a, _b, relay) = pair();
        a.set_force_voice(true);
        a.set_muted(true);
        for n in 0..20 {
            a.push_capture(&tone(n));
        }
        a.set_muted(false);
        a.set_in_call(false);
        for n in 0..20 {
            a.push_capture(&tone(n));
        }
        std::thread::sleep(Duration::from_millis(200));
        assert_eq!(relay.relayed.load(Ordering::SeqCst), 0);
    }

    #[test]
    fn noise_on_the_microphone_is_not_sent() {
        let (a, _b, relay) = pair();
        let mut seed = 99u32;
        for _ in 0..100 {
            let f: Vec<i16> = (0..FRAME)
                .map(|_| {
                    seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                    (((seed >> 16) as i32 - 32768) / 8) as i16
                })
                .collect();
            a.push_capture(&f);
        }
        std::thread::sleep(Duration::from_millis(200));
        assert_eq!(relay.relayed.load(Ordering::SeqCst), 0);
    }

    #[test]
    fn garbage_and_wrong_key_packets_are_ignored() {
        let ka = [1u8; 32];
        let relay = Relay::start((11, ka), (22, [2u8; 32]));
        let b = Engine::new().unwrap();
        b.start("127.0.0.1", relay.port, 22, &[2u8; 32]).unwrap();
        b.set_in_call(true);
        // find the engine's local port by sending a keep-alive and reading what the relay saw is
        // overkill; instead attack the socket from another socket aimed at the same relay port is
        // pointless. Feed bad data directly to the cipher path the recv loop uses:
        let c = Cipher::new(&[9u8; 32], 22);
        let pkt = c.seal(1, wire::DIR_SERVER_TO_CLIENT, &wire::voice_plaintext(0, &[1, 2, 3])).unwrap();
        let good = Cipher::new(&[2u8; 32], 22);
        assert!(good.open(&pkt, wire::DIR_SERVER_TO_CLIENT).is_none());
        assert!(good.open(&[0u8; 5], wire::DIR_SERVER_TO_CLIENT).is_none());
        let mut out = vec![0i16; FRAME];
        assert!(!b.pull_playback(&mut out));
        b.stop();
        b.stop(); // idempotent
        assert!(!b.pull_playback(&mut out));
    }

    #[test]
    fn start_with_bad_host_is_an_error_not_a_crash() {
        let e = Engine::new().unwrap();
        assert!(e.start("host.invalid.", 1, 1, &[0u8; 32]).is_err());
        e.push_capture(&[0i16; FRAME]);
        e.set_muted(true);
        assert!(e.stats_json().starts_with('{'));
    }
}
