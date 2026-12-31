//! End-to-end test against a real running server (Paper + the Horizon Voice plugin).
//!
//! It does nothing unless HV_E2E_PORT is set. CI starts Paper, then runs:
//!   HV_E2E_HOST=127.0.0.1 HV_E2E_PORT=24551 cargo test --release --test real_server -- --nocapture
//! The names Alice, Bob and Carol must be whitelisted on that server.
//!
//! Each phone here is the real Rust engine (the same one the app loads) plus the same control
//! messages the app sends, so this covers: login, whitelist, UDP proof, friends, a 1:1 call with
//! voice in both directions, and a group call where three phones hear each other.

use horizon_voice_jni::engine::Engine;
use horizon_voice_jni::wire::{Cipher, DIR_CLIENT_TO_SERVER, DIR_SERVER_TO_CLIENT};
use serde_json::{json, Value};
use std::collections::BTreeMap;
use std::net::UdpSocket;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{channel, Receiver, RecvTimeoutError};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

const FRAME: usize = 960;
const SEGMENT: usize = 1000;
const WINDOW: usize = 32 * SEGMENT;
const RTO: Duration = Duration::from_millis(300);
const CTRL_BIT: u64 = 1 << 63;

fn env() -> Option<(String, u16)> {
    let port: u16 = std::env::var("HV_E2E_PORT").ok()?.parse().ok()?;
    Some((std::env::var("HV_E2E_HOST").unwrap_or_else(|_| "127.0.0.1".into()), port))
}

/// The reliable byte stream of docs/PROTOCOL.md, written again here (a third implementation next
/// to the Java server's and the app's) so this test proves they agree on the bytes.
struct Stream {
    buf: Vec<u8>,
    base: u64,
    next_send: u64,
    last_tx: Instant,
    rcv_next: u64,
    pending: BTreeMap<u64, Vec<u8>>,
    out: Vec<Vec<u8>>,
}

impl Stream {
    fn new() -> Stream {
        Stream { buf: vec![], base: 0, next_send: 0, last_tx: Instant::now(), rcv_next: 0, pending: BTreeMap::new(), out: vec![] }
    }

    fn write(&mut self, data: &[u8]) {
        self.buf.extend_from_slice(data);
        self.pump();
    }

    fn pump(&mut self) {
        while (self.next_send - self.base) < WINDOW as u64 && (self.next_send - self.base) < self.buf.len() as u64 {
            let from = (self.next_send - self.base) as usize;
            let len = SEGMENT.min(self.buf.len() - from);
            let mut p = vec![3u8];
            p.extend_from_slice(&self.next_send.to_be_bytes());
            p.extend_from_slice(&self.buf[from..from + len]);
            if self.next_send == self.base {
                self.last_tx = Instant::now();
            }
            self.next_send += len as u64;
            self.out.push(p);
        }
    }

    fn on_ack(&mut self, next: u64) {
        if next <= self.base || next > self.base + self.buf.len() as u64 {
            return;
        }
        self.buf.drain(..(next - self.base) as usize);
        self.base = next;
        self.next_send = self.next_send.max(self.base);
        self.last_tx = Instant::now();
        self.pump();
    }

    fn tick(&mut self) {
        if !self.buf.is_empty() && self.last_tx.elapsed() >= RTO {
            self.next_send = self.base;
            self.last_tx = Instant::now();
            self.pump();
        }
    }

    fn on_segment(&mut self, off: u64, data: &[u8]) -> Vec<u8> {
        let mut got = vec![];
        if !data.is_empty() && off + data.len() as u64 > self.rcv_next && off < self.rcv_next + 64_000 {
            if off <= self.rcv_next {
                got.extend_from_slice(&data[(self.rcv_next - off) as usize..]);
                self.rcv_next += got.len() as u64;
                while let Some((&o, _)) = self.pending.iter().next() {
                    if o > self.rcv_next {
                        break;
                    }
                    let seg = self.pending.remove(&o).unwrap();
                    if o + seg.len() as u64 > self.rcv_next {
                        let add = &seg[(self.rcv_next - o) as usize..];
                        got.extend_from_slice(add);
                        self.rcv_next += add.len() as u64;
                    }
                }
            } else {
                self.pending.insert(off, data.to_vec());
            }
        }
        let mut ack = vec![4u8];
        ack.extend_from_slice(&self.rcv_next.to_be_bytes());
        self.out.push(ack);
        got
    }
}

struct Inner {
    stream: Stream,
    cipher: Cipher,
    ctr: u64,
}

/// A control connection: login datagram, then the reliable stream, pumped by a background thread.
struct Ctl {
    sock: Arc<UdpSocket>,
    inner: Arc<Mutex<Inner>>,
    rx: Receiver<Value>,
    stop: Arc<AtomicBool>,
    welcome: Value,
}

fn flush(sock: &UdpSocket, inner: &mut Inner) {
    let outs: Vec<Vec<u8>> = inner.stream.out.drain(..).collect();
    for pt in outs {
        inner.ctr += 1;
        if let Some(d) = inner.cipher.seal(inner.ctr | CTRL_BIT, DIR_CLIENT_TO_SERVER, &pt) {
            let _ = sock.send(&d);
        }
    }
}

/// Send the plaintext hello and return the server's plaintext answer.
fn hello(host: &str, port: u16, name: &str) -> (UdpSocket, Value) {
    let sock = UdpSocket::bind("0.0.0.0:0").unwrap();
    sock.connect((host, port)).unwrap();
    let mut d = vec![2u8];
    d.extend_from_slice(json!({"t":"hello","name":name,"proto":2,"device":"rust-e2e","nonce":"rust"}).to_string().as_bytes());
    sock.send(&d).unwrap();
    sock.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
    let mut buf = [0u8; 2048];
    loop {
        let n = sock.recv(&mut buf).expect("no answer to the hello datagram");
        if n > 1 && buf[0] == 2 {
            return (sock, serde_json::from_slice(&buf[1..n]).unwrap());
        }
    }
}

impl Ctl {
    fn connect(host: &str, port: u16, name: &str) -> Result<Ctl, Value> {
        let (sock, w) = hello(host, port, name);
        if w["t"] != "welcome" {
            return Err(w);
        }
        let session = w["session"].as_u64().unwrap() as u32;
        let key = base64_decode(w["key"].as_str().unwrap());
        let sock = Arc::new(sock);
        let inner = Arc::new(Mutex::new(Inner { stream: Stream::new(), cipher: Cipher::new(&key, session), ctr: 0 }));
        let (tx, rx) = channel();
        let stop = Arc::new(AtomicBool::new(false));
        {
            let (sock, inner, stop) = (sock.clone(), inner.clone(), stop.clone());
            std::thread::spawn(move || {
                let mut inbuf: Vec<u8> = vec![];
                let mut buf = [0u8; 2048];
                sock.set_read_timeout(Some(Duration::from_millis(40))).unwrap();
                while !stop.load(Ordering::Relaxed) {
                    if let Ok(n) = sock.recv(&mut buf) {
                        let mut g = inner.lock().unwrap();
                        if let Some((ctr, pt)) = g.cipher.open(&buf[..n], DIR_SERVER_TO_CLIENT) {
                            if ctr & CTRL_BIT != 0 && !pt.is_empty() {
                                match pt[0] {
                                    3 if pt.len() > 9 => {
                                        let off = u64::from_be_bytes(pt[1..9].try_into().unwrap());
                                        let got = g.stream.on_segment(off, &pt[9..]);
                                        inbuf.extend_from_slice(&got);
                                        while inbuf.len() >= 4 {
                                            let len = u32::from_be_bytes(inbuf[..4].try_into().unwrap()) as usize;
                                            if inbuf.len() < 4 + len {
                                                break;
                                            }
                                            let v: Value = serde_json::from_slice(&inbuf[4..4 + len]).unwrap();
                                            inbuf.drain(..4 + len);
                                            let _ = tx.send(v);
                                        }
                                    }
                                    4 if pt.len() == 9 => g.stream.on_ack(u64::from_be_bytes(pt[1..9].try_into().unwrap())),
                                    5 => {
                                        let _ = tx.send(json!({"t":"__closed"}));
                                    }
                                    _ => {}
                                }
                            }
                        }
                        flush(&sock, &mut g);
                    }
                    let mut g = inner.lock().unwrap();
                    g.stream.tick();
                    flush(&sock, &mut g);
                }
            });
        }
        Ok(Ctl { sock, inner, rx, stop, welcome: w })
    }

    fn send(&mut self, v: Value) {
        let b = v.to_string().into_bytes();
        let mut frame = (b.len() as u32).to_be_bytes().to_vec();
        frame.extend_from_slice(&b);
        let mut g = self.inner.lock().unwrap();
        g.stream.write(&frame);
        flush(&self.sock, &mut g);
    }

    fn recv(&mut self, ms: u64) -> Option<Value> {
        match self.rx.recv_timeout(Duration::from_millis(ms)) {
            Ok(v) => {
                assert!(v["t"] != "__closed", "the server ended the session");
                Some(v)
            }
            Err(RecvTimeoutError::Timeout) => None,
            Err(e) => panic!("control channel broke: {e}"),
        }
    }

    /// Wait for a message of `kind` that satisfies `pred`; panics after 8 s.
    fn expect(&mut self, kind: &str, pred: impl Fn(&Value) -> bool) -> Value {
        let end = Instant::now() + Duration::from_secs(8);
        while Instant::now() < end {
            if let Some(m) = self.recv(300) {
                if m["t"] == kind && pred(&m) {
                    return m;
                }
            }
        }
        panic!("did not receive {kind}");
    }
}

impl Drop for Ctl {
    fn drop(&mut self) {
        // tell the server we are leaving (kind 5), then stop the pump thread
        if let Ok(mut g) = self.inner.lock() {
            g.stream.out.push(vec![5u8]);
            flush(&self.sock, &mut g);
        }
        self.stop.store(true, Ordering::Relaxed);
    }
}

struct Phone {
    name: &'static str,
    ctl: Ctl,
    engine: Engine,
    phase: f32,
}

fn login(host: &str, port: u16, name: &'static str) -> Phone {
    let ctl = Ctl::connect(host, port, name).unwrap_or_else(|e| panic!("login of {name} failed: {e}"));
    let session = ctl.welcome["session"].as_u64().expect("session") as u32;
    let key = base64_decode(ctl.welcome["key"].as_str().expect("key"));
    let engine = Engine::new().unwrap();
    engine.start(host, port, session, &key).expect("engine start");
    Phone { name, ctl, engine, phase: 0.0 }
}

fn base64_decode(s: &str) -> [u8; 32] {
    use base64::Engine as _;
    let v = base64::engine::general_purpose::STANDARD.decode(s).expect("base64 key");
    v.try_into().expect("32-byte key")
}

fn rms(pcm: &[i16]) -> f32 {
    (pcm.iter().map(|&s| (s as f32).powi(2)).sum::<f32>() / pcm.len() as f32).sqrt()
}

/// `speakers` talk for `ms` milliseconds; returns the loudest 20 ms each phone in `listeners` heard.
fn talk(speakers: &mut [&mut Phone], listeners: &[&Phone], ms: u64) -> Vec<f32> {
    for s in speakers.iter() {
        s.engine.set_force_voice(true);
    }
    let mut peak = vec![0f32; listeners.len()];
    let mut out = vec![0i16; FRAME];
    let start = Instant::now();
    let mut n = 0u64;
    while start.elapsed() < Duration::from_millis(ms) {
        for (k, s) in speakers.iter_mut().enumerate() {
            let hz = 300.0 + 170.0 * k as f32; // different pitch per speaker
            let pcm: Vec<i16> = (0..FRAME)
                .map(|i| {
                    let t = s.phase + i as f32 / 48000.0;
                    ((t * hz * std::f32::consts::TAU).sin() * 9000.0) as i16
                })
                .collect();
            s.phase += FRAME as f32 / 48000.0;
            s.engine.push_capture(&pcm);
        }
        for (i, l) in listeners.iter().enumerate() {
            l.engine.pull_playback(&mut out);
            peak[i] = peak[i].max(rms(&out));
        }
        n += 1;
        let due = start + Duration::from_millis(20 * n);
        if let Some(wait) = due.checked_duration_since(Instant::now()) {
            std::thread::sleep(wait);
        }
    }
    for s in speakers.iter() {
        s.engine.set_force_voice(false);
    }
    // let the tail drain so the next test starts from silence
    for _ in 0..40 {
        for l in listeners {
            l.engine.pull_playback(&mut out);
        }
        std::thread::sleep(Duration::from_millis(20));
    }
    peak
}

const HEARD: f32 = 400.0; // a 9000-amplitude tone that came through Opus is far louder than this

#[test]
fn real_server_login_calls_groups_and_voice() {
    let Some((host, port)) = env() else {
        eprintln!("HV_E2E_PORT not set: skipping the real-server test");
        return;
    };

    // A name that is not on the whitelist is refused, with a clear code.
    {
        let (_s, e) = hello(&host, port, "Mallory");
        assert_eq!(e["code"], "not_whitelisted", "{e}");
        println!("ok: non-whitelisted name refused");
    }

    let mut alice = login(&host, port, "Alice");
    let mut bob = login(&host, port, "Bob");
    let mut carol = login(&host, port, "Carol");
    std::thread::sleep(Duration::from_millis(1200));
    for p in [&alice, &bob, &carol] {
        assert!(p.engine.stats_json().contains("\"udp_ok\":true"), "{} UDP not proven: {}", p.name, p.engine.stats_json());
    }
    println!("ok: UDP reaches the server and answers back for all three phones");

    // ---- friends + 1:1 call
    alice.ctl.send(json!({"t":"friend_add","name":"Bob"}));
    bob.ctl.send(json!({"t":"friend_add","name":"Alice"}));
    alice.ctl.expect("friend_state", |m| m["friends"].to_string().contains("Bob"));
    alice.ctl.send(json!({"t":"call_start","name":"Bob"}));
    bob.ctl.expect("call_incoming", |_| true);
    bob.ctl.send(json!({"t":"call_accept","name":"Alice"}));
    alice.ctl.expect("call_state", |m| m["state"] == "active");
    bob.ctl.expect("call_state", |m| m["state"] == "active");
    alice.engine.set_in_call(true);
    bob.engine.set_in_call(true);
    println!("ok: friends and a 1:1 call are up");

    let heard = talk(&mut [&mut alice], &[&bob], 1800);
    assert!(heard[0] > HEARD, "Bob did not hear Alice (loudest {:.0})", heard[0]);
    let heard = talk(&mut [&mut bob], &[&alice], 1800);
    assert!(heard[0] > HEARD, "Alice did not hear Bob (loudest {:.0})", heard[0]);
    println!("ok: voice goes both ways in the 1:1 call");

    alice.ctl.send(json!({"t":"call_end","name":"Bob"}));
    alice.ctl.expect("call_state", |m| m["state"] == "ended");
    bob.ctl.expect("call_state", |m| m["state"] == "ended");
    alice.engine.set_in_call(false);
    bob.engine.set_in_call(false);

    // ---- group call with three phones
    alice.ctl.send(json!({"t":"group_create","name":"E2E","members":["Bob","Carol"]}));
    let r = alice.ctl.expect("group_result", |_| true);
    assert_eq!(r["ok"], true, "{r}");
    let id = r["id"].as_str().unwrap().to_string();
    for p in [&mut alice, &mut bob, &mut carol] {
        p.ctl.expect("group_state", |m| m["groups"].to_string().contains("E2E"));
    }
    alice.ctl.send(json!({"t":"group_join","id":id}));
    bob.ctl.expect("group_ring", |m| m["from"] == "Alice");
    for p in [&mut bob, &mut carol] {
        p.ctl.send(json!({"t":"group_join","id":id}));
    }
    let mut carol_room = Value::Null;
    for p in [&mut alice, &mut bob, &mut carol] {
        let rs = p.ctl.expect("room_state", |m| m["members"].as_array().map_or(0, |a| a.len()) == 3);
        if p.name == "Carol" {
            carol_room = rs;
        }
        p.engine.set_in_call(true);
    }
    println!("ok: group created, ring delivered, three phones in the room");

    let h = talk(&mut [&mut alice], &[&bob, &carol], 1800);
    assert!(h[0] > HEARD && h[1] > HEARD, "group: Alice not heard by both: {h:?}");
    let h = talk(&mut [&mut bob], &[&alice, &carol], 1800);
    assert!(h[0] > HEARD && h[1] > HEARD, "group: Bob not heard by both: {h:?}");
    let h = talk(&mut [&mut carol], &[&alice, &bob], 1800);
    assert!(h[0] > HEARD && h[1] > HEARD, "group: Carol not heard by both: {h:?}");
    println!("ok: in the group everyone hears everyone");

    // two people talking at once reach the third phone together
    let h = talk(&mut [&mut alice, &mut bob], &[&carol], 1800);
    assert!(h[0] > HEARD, "group: Carol heard nobody when two spoke: {h:?}");
    println!("ok: two voices at once are mixed");

    // Carol mutes Alice only for herself: Bob is still heard, Alice is not, and unmuting brings her back.
    let alice_slot = carol_room["slots"]
        .as_array()
        .and_then(|a| a.iter().find(|e| e["name"] == "Alice"))
        .and_then(|e| e["slot"].as_u64())
        .expect("room_state lists Alice's slot") as u8;
    carol.engine.set_speaker(alice_slot, true, 1.0);
    let h = talk(&mut [&mut alice], &[&carol], 1500);
    assert!(h[0] < HEARD, "Carol still hears Alice after muting her: {h:?}");
    let h = talk(&mut [&mut bob], &[&carol], 1500);
    assert!(h[0] > HEARD, "Carol stopped hearing Bob when she muted Alice: {h:?}");
    carol.engine.set_speaker(alice_slot, false, 1.0);
    let h = talk(&mut [&mut alice], &[&carol], 1500);
    assert!(h[0] > HEARD, "Carol did not hear Alice again after unmuting: {h:?}");
    println!("ok: muting one person affects only that person");

    for p in [&mut alice, &mut bob, &mut carol] {
        p.ctl.send(json!({"t":"group_call_leave"}));
        p.ctl.expect("room_left", |_| true);
        p.engine.set_in_call(false);
    }
    alice.ctl.send(json!({"t":"group_delete","id":id}));
    assert_eq!(alice.ctl.expect("group_result", |_| true)["ok"], true);
    println!("ok: everyone left, group deleted");

    // ---- group password
    alice.ctl.send(json!({"t":"group_create","name":"Secret","members":[],"password":"s3cret"}));
    let r = alice.ctl.expect("group_result", |_| true);
    assert_eq!(r["ok"], true, "{r}");
    let sid = r["id"].as_str().unwrap().to_string();
    bob.ctl.send(json!({"t":"group_list"}));
    let dir = bob.ctl.expect("group_directory", |m| m["groups"].to_string().contains("Secret"));
    let entry = dir["groups"].as_array().unwrap().iter().find(|g| g["name"] == "Secret").unwrap().clone();
    assert_eq!(entry["locked"], true, "{entry}");
    bob.ctl.send(json!({"t":"group_enter","id":sid,"password":"wrong"}));
    let r = bob.ctl.expect("group_result", |_| true);
    assert_eq!(r["ok"], false, "wrong password let Bob in: {r}");
    bob.ctl.send(json!({"t":"group_enter","id":sid,"password":"s3cret"}));
    let r = bob.ctl.expect("group_result", |_| true);
    assert_eq!(r["ok"], true, "right password refused: {r}");
    bob.ctl.expect("group_state", |m| m["groups"].to_string().contains("Secret"));
    alice.ctl.send(json!({"t":"group_delete","id":sid}));
    assert_eq!(alice.ctl.expect("group_result", |_| true)["ok"], true);
    println!("ok: password group refuses a wrong password and accepts the right one");
}
