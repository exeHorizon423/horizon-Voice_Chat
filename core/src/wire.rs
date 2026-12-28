//! UDP packet format from docs/PROTOCOL.md.
//!
//! Datagram = 13-byte header (version, session, counter) + ChaCha20-Poly1305 ciphertext.
//! Nonce = 4-byte direction prefix + 8-byte counter. The header is the associated data.

use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{ChaCha20Poly1305, Key, Nonce};

pub const VERSION: u8 = 1;
pub const HEADER_LEN: usize = 13;
pub const TAG_LEN: usize = 16;
pub const MAX_DATAGRAM: usize = 1200;
pub const DIR_CLIENT_TO_SERVER: u32 = 0;
pub const DIR_SERVER_TO_CLIENT: u32 = 1;

pub const KIND_VOICE: u8 = 0;
pub const KIND_KEEPALIVE: u8 = 1;
/// Server to phone, group rooms only: one slot byte (which speaker), then timestamp and Opus.
pub const KIND_VOICE_FROM: u8 = 2;
/// Speaker number used for the other side of a 1:1 call.
pub const SPEAKER_PEER: u8 = 255;

pub struct Cipher {
    aead: ChaCha20Poly1305,
    session: u32,
}

fn nonce(direction: u32, counter: u64) -> Nonce {
    let mut n = [0u8; 12];
    n[..4].copy_from_slice(&direction.to_be_bytes());
    n[4..].copy_from_slice(&counter.to_be_bytes());
    *Nonce::from_slice(&n)
}

impl Cipher {
    pub fn new(key: &[u8; 32], session: u32) -> Self {
        Cipher {
            aead: ChaCha20Poly1305::new(Key::from_slice(key)),
            session,
        }
    }

    pub fn session(&self) -> u32 {
        self.session
    }

    fn header(&self, counter: u64) -> [u8; HEADER_LEN] {
        let mut h = [0u8; HEADER_LEN];
        h[0] = VERSION;
        h[1..5].copy_from_slice(&self.session.to_be_bytes());
        h[5..13].copy_from_slice(&counter.to_be_bytes());
        h
    }

    /// Build a datagram. Returns `None` only if encryption fails (it should not).
    pub fn seal(&self, counter: u64, direction: u32, plaintext: &[u8]) -> Option<Vec<u8>> {
        let header = self.header(counter);
        let ct = self
            .aead
            .encrypt(
                &nonce(direction, counter),
                Payload {
                    msg: plaintext,
                    aad: &header,
                },
            )
            .ok()?;
        let mut out = Vec::with_capacity(HEADER_LEN + ct.len());
        out.extend_from_slice(&header);
        out.extend_from_slice(&ct);
        Some(out)
    }

    /// Verify and decrypt a datagram. Returns `(counter, plaintext)`; `None` for anything that is
    /// not a valid packet for this session (wrong version, session, size or tag).
    pub fn open(&self, datagram: &[u8], direction: u32) -> Option<(u64, Vec<u8>)> {
        if datagram.len() < HEADER_LEN + TAG_LEN || datagram.len() > MAX_DATAGRAM + 64 {
            return None;
        }
        if datagram[0] != VERSION {
            return None;
        }
        let session = u32::from_be_bytes(datagram[1..5].try_into().ok()?);
        if session != self.session {
            return None;
        }
        let counter = u64::from_be_bytes(datagram[5..13].try_into().ok()?);
        let pt = self
            .aead
            .decrypt(
                &nonce(direction, counter),
                Payload {
                    msg: &datagram[HEADER_LEN..],
                    aad: &datagram[..HEADER_LEN],
                },
            )
            .ok()?;
        Some((counter, pt))
    }
}

/// Plaintext of a voice packet: kind 0, u32 timestamp (48 kHz samples), Opus frame.
pub fn voice_plaintext(timestamp: u32, opus: &[u8]) -> Vec<u8> {
    let mut v = Vec::with_capacity(5 + opus.len());
    v.push(KIND_VOICE);
    v.extend_from_slice(&timestamp.to_be_bytes());
    v.extend_from_slice(opus);
    v
}

pub fn keepalive_plaintext() -> Vec<u8> {
    vec![KIND_KEEPALIVE]
}

pub enum Plain<'a> {
    Voice { speaker: u8, timestamp: u32, opus: &'a [u8] },
    KeepAlive,
}

pub fn parse_plaintext(pt: &[u8]) -> Option<Plain<'_>> {
    match *pt.first()? {
        KIND_VOICE if pt.len() > 5 => Some(Plain::Voice {
            speaker: SPEAKER_PEER,
            timestamp: u32::from_be_bytes(pt[1..5].try_into().ok()?),
            opus: &pt[5..],
        }),
        KIND_VOICE_FROM if pt.len() > 6 => Some(Plain::Voice {
            speaker: pt[1],
            timestamp: u32::from_be_bytes(pt[2..6].try_into().ok()?),
            opus: &pt[6..],
        }),
        KIND_KEEPALIVE => Some(Plain::KeepAlive),
        _ => None,
    }
}

/// Sliding replay window (64 packets) for received counters.
#[derive(Default)]
pub struct ReplayWindow {
    highest: Option<u64>,
    mask: u64, // bit i set = (highest - i) seen
}

impl ReplayWindow {
    /// Returns true if the counter is new (and records it).
    pub fn accept(&mut self, counter: u64) -> bool {
        match self.highest {
            None => {
                self.highest = Some(counter);
                self.mask = 1;
                true
            }
            Some(h) if counter > h => {
                let shift = counter - h;
                self.mask = if shift >= 64 { 0 } else { self.mask << shift };
                self.mask |= 1;
                self.highest = Some(counter);
                true
            }
            Some(h) => {
                let back = h - counter;
                if back >= 64 {
                    return false;
                }
                let bit = 1u64 << back;
                if self.mask & bit != 0 {
                    return false;
                }
                self.mask |= bit;
                true
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn key() -> [u8; 32] {
        let mut k = [0u8; 32];
        for (i, b) in k.iter_mut().enumerate() {
            *b = i as u8;
        }
        k
    }

    #[test]
    fn round_trip() {
        let c = Cipher::new(&key(), 0xdead_beef);
        let pkt = c.seal(7, DIR_CLIENT_TO_SERVER, b"hello").unwrap();
        assert_eq!(pkt[0], 1);
        let (ctr, pt) = c.open(&pkt, DIR_CLIENT_TO_SERVER).unwrap();
        assert_eq!((ctr, pt.as_slice()), (7, &b"hello"[..]));
    }

    #[test]
    fn wrong_direction_tamper_and_session_rejected() {
        let c = Cipher::new(&key(), 5);
        let pkt = c.seal(1, DIR_CLIENT_TO_SERVER, b"x").unwrap();
        assert!(c.open(&pkt, DIR_SERVER_TO_CLIENT).is_none());
        let mut bad = pkt.clone();
        *bad.last_mut().unwrap() ^= 1;
        assert!(c.open(&bad, DIR_CLIENT_TO_SERVER).is_none());
        let mut hdr = pkt.clone();
        hdr[6] ^= 1; // counter changed: AAD and nonce no longer match
        assert!(c.open(&hdr, DIR_CLIENT_TO_SERVER).is_none());
        let other = Cipher::new(&key(), 6);
        assert!(other.open(&pkt, DIR_CLIENT_TO_SERVER).is_none());
        assert!(c.open(&pkt[..20], DIR_CLIENT_TO_SERVER).is_none());
        assert!(c.open(&[], DIR_CLIENT_TO_SERVER).is_none());
    }

    fn unhex(h: &str) -> Vec<u8> {
        (0..h.len() / 2)
            .map(|i| u8::from_str_radix(&h[2 * i..2 * i + 2], 16).unwrap())
            .collect()
    }

    /// Packets produced by the Java server's `PacketCrypto.seal` (key = 0..31, session 0xdeadbeef,
    /// counter 7, plaintext "hello"). The Rust client must read them and write identical bytes.
    #[test]
    fn interoperates_with_the_java_server() {
        let c = Cipher::new(&key(), 0xdead_beef);
        let to_server = unhex("01deadbeef00000000000000074023792f21915a96d6fc3d52b9346a4ebb431d0a51");
        let to_client = unhex("01deadbeef00000000000000078399b01a959ea3b10683b994e6584c7e63d891ec19");
        assert_eq!(c.seal(7, DIR_CLIENT_TO_SERVER, b"hello").unwrap(), to_server);
        assert_eq!(c.seal(7, DIR_SERVER_TO_CLIENT, b"hello").unwrap(), to_client);
        let (ctr, pt) = c.open(&to_client, DIR_SERVER_TO_CLIENT).unwrap();
        assert_eq!((ctr, pt.as_slice()), (7, &b"hello"[..]));
    }

    #[test]
    fn plaintext_parse() {
        let p = voice_plaintext(960, &[1, 2, 3]);
        match parse_plaintext(&p) {
            Some(Plain::Voice { timestamp, opus, .. }) => {
                assert_eq!(timestamp, 960);
                assert_eq!(opus, &[1, 2, 3]);
            }
            _ => panic!("not voice"),
        }
        assert!(matches!(
            parse_plaintext(&keepalive_plaintext()),
            Some(Plain::KeepAlive)
        ));
        assert!(parse_plaintext(&[]).is_none());
        assert!(parse_plaintext(&[0, 0, 0, 0, 1]).is_none()); // voice with empty opus
        assert!(parse_plaintext(&[9]).is_none());
    }

    #[test]
    fn group_voice_carries_the_speaker_slot() {
        let mut p = vec![KIND_VOICE_FROM, 7];
        p.extend_from_slice(&960u32.to_be_bytes());
        p.extend_from_slice(&[1, 2, 3]);
        match parse_plaintext(&p) {
            Some(Plain::Voice { speaker, timestamp, opus }) => {
                assert_eq!((speaker, timestamp, opus), (7, 960, &[1u8, 2, 3][..]));
            }
            _ => panic!("kind 2 must parse"),
        }
        assert!(parse_plaintext(&[KIND_VOICE_FROM, 7, 0, 0, 0, 1]).is_none()); // no opus bytes
        match parse_plaintext(&voice_plaintext(5, &[9])) {
            Some(Plain::Voice { speaker, .. }) => assert_eq!(speaker, SPEAKER_PEER),
            _ => panic!(),
        }
    }

    #[test]
    fn replay_window() {
        let mut w = ReplayWindow::default();
        assert!(w.accept(10));
        assert!(!w.accept(10));
        assert!(w.accept(12));
        assert!(w.accept(11)); // reordered, still new
        assert!(!w.accept(11));
        assert!(w.accept(100));
        assert!(!w.accept(10)); // too old now
        assert!(w.accept(99));
    }
}
