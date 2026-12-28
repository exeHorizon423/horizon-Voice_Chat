//! End-to-end test against a real running server (Paper + the Horizon Voice plugin).
//!
//! It does nothing unless HV_E2E_TCP is set. CI starts Paper, then runs:
//!   HV_E2E_HOST=127.0.0.1 HV_E2E_TCP=24551 cargo test --release --test real_server -- --nocapture
//! The names Alice, Bob and Carol must be whitelisted on that server.
//!
//! Each phone here is the real Rust engine (the same one the app loads) plus the same control
//! messages the app sends, so this covers: login, whitelist, UDP proof, friends, a 1:1 call with
//! voice in both directions, and a group call where three phones hear each other.

use horizon_voice_jni::engine::Engine;
use serde_json::{json, Value};
use std::io::{ErrorKind, Read, Write};
use std::net::TcpStream;
use std::time::{Duration, Instant};

const FRAME: usize = 960;

fn env() -> Option<(String, u16)> {
    let port: u16 = std::env::var("HV_E2E_TCP").ok()?.parse().ok()?;
    Some((std::env::var("HV_E2E_HOST").unwrap_or_else(|_| "127.0.0.1".into()), port))
}

struct Ctl(TcpStream);

impl Ctl {
    fn connect(host: &str, port: u16) -> Ctl {
        let s = TcpStream::connect((host, port)).expect("TCP connect to the voice port");
        s.set_nodelay(true).ok();
        Ctl(s)
    }

    fn send(&mut self, v: Value) {
        let b = v.to_string().into_bytes();
        self.0.write_all(&(b.len() as u32).to_be_bytes()).unwrap();
        self.0.write_all(&b).unwrap();
    }

    fn recv(&mut self, ms: u64) -> Option<Value> {
        self.0.set_read_timeout(Some(Duration::from_millis(ms))).unwrap();
        let mut h = [0u8; 4];
        match self.0.read_exact(&mut h) {
            Ok(()) => {}
            Err(e) if matches!(e.kind(), ErrorKind::WouldBlock | ErrorKind::TimedOut) => return None,
            Err(e) => panic!("control connection broke: {e}"),
        }
        let n = u32::from_be_bytes(h) as usize;
        let mut body = vec![0u8; n];
        self.0.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
        self.0.read_exact(&mut body).unwrap();
        Some(serde_json::from_slice(&body).unwrap())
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

struct Phone {
    name: &'static str,
    ctl: Ctl,
    engine: Engine,
    phase: f32,
}

fn login(host: &str, port: u16, name: &'static str) -> Phone {
    let mut ctl = Ctl::connect(host, port);
    ctl.send(json!({"t":"hello","name":name,"proto":1,"device":"rust-e2e"}));
    let w = ctl.expect("welcome", |_| true);
    let session = w["session"].as_u64().expect("session") as u32;
    let key = base64_decode(w["key"].as_str().expect("key"));
    let udp = w["udp_port"].as_u64().expect("udp_port") as u16;
    let engine = Engine::new().unwrap();
    engine.start(host, udp, session, &key).expect("engine start");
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
        eprintln!("HV_E2E_TCP not set: skipping the real-server test");
        return;
    };

    // A name that is not on the whitelist is refused, with a clear code.
    {
        let mut c = Ctl::connect(&host, port);
        c.send(json!({"t":"hello","name":"Mallory","proto":1,"device":"rust-e2e"}));
        let e = c.expect("error", |_| true);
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
