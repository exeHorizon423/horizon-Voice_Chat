//! Speaker side: adaptive jitter buffer, Opus decoding with loss concealment and FEC.

use audiopus::coder::Decoder;
use audiopus::{Channels, SampleRate};
use std::collections::BTreeMap;

use crate::capture::FRAME;

const MAX_BUFFERED: usize = 60; // 1.2 s: hard bound, so memory cannot grow
const MIN_TARGET: usize = 2; // 40 ms
const MAX_TARGET: usize = 10; // 200 ms
const MAX_PLC: u32 = 3; // conceal at most 60 ms, then treat the talk spurt as ended

pub struct Playback {
    decoder: Decoder,
    frames: BTreeMap<u32, Vec<u8>>, // frame index (timestamp / 960) -> opus
    next: u32,
    playing: bool,
    plc_run: u32,
    target: usize,
    // jitter estimate (milliseconds)
    last_arrival_ms: Option<(u64, u32)>,
    jitter_ms: f32,
    pub received: u64,
    pub dropped_late: u64,
    pub concealed: u64,
    pub recovered_fec: u64,
}

/// `a` is before `b` in wrapping frame-index order.
fn before(a: u32, b: u32) -> bool {
    (b.wrapping_sub(a) as i32) > 0
}

impl Playback {
    pub fn new() -> Result<Self, String> {
        Ok(Playback {
            decoder: Decoder::new(SampleRate::Hz48000, Channels::Mono)
                .map_err(|e| format!("opus decoder: {e:?}"))?,
            frames: BTreeMap::new(),
            next: 0,
            playing: false,
            plc_run: 0,
            target: 3,
            last_arrival_ms: None,
            jitter_ms: 0.0,
            received: 0,
            dropped_late: 0,
            concealed: 0,
            recovered_fec: 0,
        })
    }

    pub fn is_playing(&self) -> bool {
        self.playing
    }

    pub fn buffered(&self) -> usize {
        self.frames.len()
    }

    pub fn target_frames(&self) -> usize {
        self.target
    }

    /// Store a received Opus frame. `now_ms` is a monotonic clock in milliseconds.
    pub fn push(&mut self, timestamp: u32, opus: &[u8], now_ms: u64) {
        if opus.is_empty() || opus.len() > 1000 {
            return;
        }
        self.received += 1;
        let idx = timestamp / FRAME as u32;

        // Jitter: how far the arrival gap differs from the sender's gap, smoothed.
        if let Some((prev_ms, prev_idx)) = self.last_arrival_ms {
            let sent_gap = idx.wrapping_sub(prev_idx) as i32;
            if (0..50).contains(&sent_gap) {
                let expected = sent_gap as f32 * 20.0;
                let actual = now_ms.saturating_sub(prev_ms) as f32;
                let dev = (actual - expected).abs();
                self.jitter_ms += (dev - self.jitter_ms) / 16.0;
                let want = ((self.jitter_ms * 3.0 + 20.0) / 20.0).ceil() as usize;
                self.target = want.clamp(MIN_TARGET, MAX_TARGET);
            }
        }
        self.last_arrival_ms = Some((now_ms, idx));

        if self.playing && before(idx, self.next) {
            self.dropped_late += 1;
            return;
        }
        if self.frames.contains_key(&idx) {
            return; // duplicate
        }
        self.frames.insert(idx, opus.to_vec());
        while self.frames.len() > MAX_BUFFERED {
            if let Some(&k) = self.frames.keys().next() {
                self.frames.remove(&k);
            }
        }
    }

    fn earliest(&self) -> Option<u32> {
        // keys are not wrap-aware in a BTreeMap; pick the one that is before all others
        let mut best: Option<u32> = None;
        for &k in self.frames.keys() {
            best = match best {
                None => Some(k),
                Some(b) if before(k, b) => Some(k),
                other => other,
            };
        }
        best
    }

    fn decode(&mut self, data: Option<&[u8]>, fec: bool, out: &mut [i16]) -> bool {
        let packet = match data.map(audiopus::packet::Packet::try_from).transpose() {
            Ok(p) => p,
            Err(_) => {
                out.fill(0);
                return false;
            }
        };
        let signals = match audiopus::MutSignals::try_from(&mut out[..]) {
            Ok(m) => m,
            Err(_) => return false,
        };
        match self.decoder.decode(packet, signals, fec) {
            Ok(n) if n == FRAME => true,
            Ok(n) => {
                for s in out[n.min(FRAME)..].iter_mut() {
                    *s = 0;
                }
                n > 0
            }
            Err(_) => {
                out.fill(0);
                false
            }
        }
    }

    /// Fill `out` (960 samples) with the next 20 ms. Returns true while there is speech to play.
    pub fn pull(&mut self, out: &mut [i16]) -> bool {
        if out.len() != FRAME {
            out.fill(0);
            return false;
        }
        if !self.playing {
            if self.frames.len() >= self.target {
                self.next = self.earliest().unwrap_or(0);
                self.playing = true;
                self.plc_run = 0;
            } else {
                out.fill(0);
                return false;
            }
        }

        let next = self.next;
        if let Some(data) = self.frames.remove(&next) {
            self.next = next.wrapping_add(1);
            self.plc_run = 0;
            let ok = self.decode(Some(&data), false, out);
            return ok;
        }

        // The wanted frame is missing.
        let after = next.wrapping_add(1);
        if let Some(data) = self.frames.get(&after).cloned() {
            // The following frame carries FEC for this one.
            self.next = after;
            if self.decode(Some(&data), true, out) {
                self.recovered_fec += 1;
            } else {
                self.concealed += 1;
            }
            return true;
        }
        if self.frames.is_empty() {
            self.plc_run += 1;
            if self.plc_run <= MAX_PLC {
                self.next = after;
                self.concealed += 1;
                self.decode(None, false, out);
                return true;
            }
            // Nothing has arrived for a while: the talk spurt ended.
            self.playing = false;
            out.fill(0);
            return false;
        }
        // Later frames exist but not the next ones: a gap larger than one frame.
        if let Some(e) = self.earliest() {
            let gap = e.wrapping_sub(next);
            if gap > 8 {
                // Sender was silent (DTX) and started a new spurt: jump to it.
                self.playing = false;
                out.fill(0);
                return false;
            }
        }
        self.next = after;
        self.concealed += 1;
        self.decode(None, false, out);
        true
    }
}

const MAX_SPEAKERS: usize = 16;
const SPEAKER_IDLE_MS: u64 = 15_000;

/// Everyone who can be heard at once. A 1:1 call has one speaker; a group room has up to 16, each
/// with their own jitter buffer and Opus decoder (an Opus decoder cannot be shared between voices).
pub struct Mixer {
    speakers: std::collections::HashMap<u8, (Playback, u64)>, // speaker -> (stream, last packet ms)
    scratch: Vec<i16>,
    /// The listener's own choice per speaker: (muted, gain 0.0..=2.0). Kept for slots that are not talking now.
    controls: std::collections::HashMap<u8, (bool, f32)>,
}

/// A speaker counts as "talking" while their last packet is this recent (a talker sends every 20 ms).
pub const TALKING_MS: u64 = 400;

impl Mixer {
    pub fn new() -> Result<Self, String> {
        Ok(Mixer {
            speakers: std::collections::HashMap::new(),
            scratch: vec![0; FRAME],
            controls: std::collections::HashMap::new(),
        })
    }

    /// Mute one speaker or change how loud they are (1.0 = normal, 2.0 = double). Applies to the
    /// speaker's slot now and whenever that slot talks later.
    pub fn set_speaker(&mut self, slot: u8, muted: bool, gain: f32) {
        self.controls.insert(slot, (muted, gain.clamp(0.0, 2.0)));
    }

    pub fn controls(&self) -> std::collections::HashMap<u8, (bool, f32)> {
        self.controls.clone()
    }

    pub fn restore_controls(&mut self, c: std::collections::HashMap<u8, (bool, f32)>) {
        self.controls = c;
    }

    /// Slots whose last packet arrived within [`TALKING_MS`]: who is talking right now.
    pub fn talking(&self, now_ms: u64) -> Vec<u8> {
        let mut v: Vec<u8> = self
            .speakers
            .iter()
            .filter(|(_, (_, last))| now_ms.saturating_sub(*last) < TALKING_MS)
            .map(|(slot, _)| *slot)
            .collect();
        v.sort_unstable();
        v
    }

    pub fn speakers(&self) -> usize {
        self.speakers.len()
    }

    pub fn push(&mut self, speaker: u8, timestamp: u32, opus: &[u8], now_ms: u64) {
        if !self.speakers.contains_key(&speaker) {
            if self.speakers.len() >= MAX_SPEAKERS {
                return;
            }
            match Playback::new() {
                Ok(p) => {
                    self.speakers.insert(speaker, (p, now_ms));
                }
                Err(_) => return,
            }
        }
        if let Some((p, last)) = self.speakers.get_mut(&speaker) {
            *last = now_ms;
            p.push(timestamp, opus, now_ms);
        }
    }

    /// Fill `out` (960 samples) with the sum of everyone who is talking. True while anyone is audible.
    pub fn pull(&mut self, out: &mut [i16], now_ms: u64) -> bool {
        if out.len() != FRAME {
            out.fill(0);
            return false;
        }
        let mut any = false;
        let mut acc = [0i32; FRAME];
        for (slot, (p, _)) in self.speakers.iter_mut() {
            // Always pull so a muted speaker's decoder and jitter buffer keep running in step.
            if p.pull(&mut self.scratch) {
                let (muted, gain) = self.controls.get(slot).copied().unwrap_or((false, 1.0));
                if muted {
                    continue;
                }
                any = true;
                for (a, s) in acc.iter_mut().zip(self.scratch.iter()) {
                    *a += (*s as f32 * gain) as i32;
                }
            }
        }
        self.speakers
            .retain(|_, (p, last)| p.is_playing() || now_ms.saturating_sub(*last) < SPEAKER_IDLE_MS);
        for (o, a) in out.iter_mut().zip(acc.iter()) {
            *o = (*a).clamp(i16::MIN as i32, i16::MAX as i32) as i16;
        }
        any
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use audiopus::coder::Encoder;
    use audiopus::{Application, Bitrate};

    fn encode_tone(frames: usize) -> Vec<Vec<u8>> {
        let mut e = Encoder::new(SampleRate::Hz48000, Channels::Mono, Application::Voip).unwrap();
        e.set_bitrate(Bitrate::BitsPerSecond(24000)).unwrap();
        e.set_inband_fec(true).unwrap();
        e.set_packet_loss_perc(20).unwrap();
        let mut out = Vec::new();
        for f in 0..frames {
            let pcm: Vec<i16> = (0..FRAME)
                .map(|i| (((f * FRAME + i) as f32 * 0.06).sin() * 9000.0) as i16)
                .collect();
            let mut buf = [0u8; 400];
            let n = e.encode(&pcm, &mut buf).unwrap();
            out.push(buf[..n].to_vec());
        }
        out
    }

    fn energy(f: &[i16]) -> f32 {
        (f.iter().map(|&s| (s as f32).powi(2)).sum::<f32>() / f.len() as f32).sqrt()
    }

    #[test]
    fn plays_in_order_after_prebuffering() {
        let enc = encode_tone(20);
        let mut p = Playback::new().unwrap();
        let mut out = vec![0i16; FRAME];
        assert!(!p.pull(&mut out)); // nothing yet
        for (i, f) in enc.iter().enumerate().take(5) {
            p.push((i * FRAME) as u32, f, i as u64 * 20);
        }
        let mut played = 0;
        for _ in 0..5 {
            if p.pull(&mut out) {
                played += 1;
            }
        }
        assert_eq!(played, 5);
        assert!(energy(&out) > 500.0);
    }

    #[test]
    fn reordered_packets_are_played_in_order_and_duplicates_ignored() {
        let enc = encode_tone(10);
        let mut p = Playback::new().unwrap();
        for &i in &[1usize, 0, 3, 2, 2, 4] {
            p.push((i * FRAME) as u32, &enc[i], 100);
        }
        assert_eq!(p.buffered(), 5);
        let mut out = vec![0i16; FRAME];
        let mut n = 0;
        while p.pull(&mut out) {
            n += 1;
            if n > 20 {
                break;
            }
        }
        assert!(n >= 5, "played {n}");
    }

    #[test]
    fn lost_packet_is_recovered_with_fec_not_silence() {
        let enc = encode_tone(12);
        let mut p = Playback::new().unwrap();
        for (i, f) in enc.iter().enumerate().take(8) {
            if i == 4 {
                continue; // lost on the network
            }
            p.push((i * FRAME) as u32, f, i as u64 * 20);
        }
        let mut out = vec![0i16; FRAME];
        let mut e = Vec::new();
        for _ in 0..8 {
            assert!(p.pull(&mut out));
            e.push(energy(&out));
        }
        assert_eq!(p.recovered_fec + p.concealed, 1);
        assert!(p.recovered_fec == 1, "fec {}", p.recovered_fec);
        assert!(e[4] > 300.0, "lost frame energy {}", e[4]);
    }

    #[test]
    fn late_packet_is_dropped_and_buffer_is_bounded() {
        let enc = encode_tone(3);
        let mut p = Playback::new().unwrap();
        for i in 0..3 {
            p.push((i * FRAME) as u32, &enc[i], 0);
        }
        let mut out = vec![0i16; FRAME];
        for _ in 0..3 {
            p.pull(&mut out);
        }
        p.push(0, &enc[0], 500);
        assert_eq!(p.dropped_late, 1);
        for i in 100..1000u32 {
            p.push(i * FRAME as u32, &enc[1], 1000);
        }
        assert!(p.buffered() <= MAX_BUFFERED);
    }

    #[test]
    fn garbage_opus_does_not_panic_and_spurt_end_returns_to_idle() {
        let mut p = Playback::new().unwrap();
        for i in 0..5u32 {
            p.push(i * FRAME as u32, &[0xff, 0xfe, 0x00, 0x13, 0x37], 0);
        }
        let mut out = vec![0i16; FRAME];
        for _ in 0..30 {
            p.pull(&mut out);
        }
        assert!(!p.is_playing());
        assert!(!p.pull(&mut out));
        assert!(out.iter().all(|&s| s == 0));
        p.push(0, &[], 0); // empty and oversized are ignored
        p.push(0, &vec![1u8; 5000], 0);
        assert_eq!(p.buffered(), 0);
    }

    #[test]
    fn jitter_raises_the_target_delay() {
        let enc = encode_tone(60);
        let mut calm = Playback::new().unwrap();
        let mut shaky = Playback::new().unwrap();
        let mut t = 0u64;
        for i in 0..60usize {
            calm.push((i * FRAME) as u32, &enc[i], i as u64 * 20);
            t += if i % 2 == 0 { 5 } else { 55 }; // arrivals bunch up and spread out
            shaky.push((i * FRAME) as u32, &enc[i], t);
        }
        assert_eq!(calm.target_frames(), MIN_TARGET);
        assert!(shaky.target_frames() > calm.target_frames());
    }

    #[test]
    fn new_talk_spurt_after_silence_restarts_cleanly() {
        let enc = encode_tone(10);
        let mut p = Playback::new().unwrap();
        for i in 0..4usize {
            p.push((i * FRAME) as u32, &enc[i], 0);
        }
        let mut out = vec![0i16; FRAME];
        for _ in 0..10 {
            p.pull(&mut out);
        }
        assert!(!p.is_playing());
        // sender was quiet for 3 s, then talks again
        for i in 0..4usize {
            p.push(((200 + i) * FRAME) as u32, &enc[i], 3000);
        }
        let mut played = 0;
        for _ in 0..6 {
            if p.pull(&mut out) {
                played += 1;
            }
        }
        assert!(played >= 4, "played {played}");
    }

    #[test]
    fn two_speakers_are_mixed_and_one_is_enough_to_be_heard() {
        let enc = encode_tone(12);
        let mut m = Mixer::new().unwrap();
        let mut out = vec![0i16; FRAME];
        assert!(!m.pull(&mut out, 0));
        for (i, f) in enc.iter().enumerate().take(6) {
            m.push(1, (i * FRAME) as u32, f, i as u64 * 20);
            m.push(2, (i * FRAME) as u32, f, i as u64 * 20);
        }
        assert_eq!(m.speakers(), 2);
        let mut both = 0f32;
        for _ in 0..4 {
            assert!(m.pull(&mut out, 100));
            both = both.max(energy(&out));
        }
        let mut solo = Mixer::new().unwrap();
        for (i, f) in enc.iter().enumerate().take(6) {
            solo.push(1, (i * FRAME) as u32, f, i as u64 * 20);
        }
        let mut one = 0f32;
        for _ in 0..4 {
            assert!(solo.pull(&mut out, 100));
            one = one.max(energy(&out));
        }
        assert!(both > one * 1.5, "two voices {both} vs one {one}");
    }

    #[test]
    fn silent_speakers_are_dropped_and_the_count_is_capped() {
        let enc = encode_tone(3);
        let mut m = Mixer::new().unwrap();
        for sp in 0..40u8 {
            m.push(sp, 0, &enc[0], 0);
        }
        assert_eq!(m.speakers(), MAX_SPEAKERS);
        let mut out = vec![0i16; FRAME];
        m.pull(&mut out, SPEAKER_IDLE_MS + 1);
        assert_eq!(m.speakers(), 0);
    }

    #[test]
    fn mixing_never_overflows() {
        let mut m = Mixer::new().unwrap();
        // loud tone from many speakers
        let mut e = Encoder::new(SampleRate::Hz48000, Channels::Mono, Application::Voip).unwrap();
        let pcm: Vec<i16> = (0..FRAME).map(|i| ((i as f32 * 0.06).sin() * 30000.0) as i16).collect();
        let mut buf = [0u8; 400];
        let n = e.encode(&pcm, &mut buf).unwrap();
        for sp in 0..8u8 {
            for f in 0..4u32 {
                m.push(sp, f * FRAME as u32, &buf[..n], 0);
            }
        }
        let mut out = vec![0i16; FRAME];
        for _ in 0..3 {
            m.pull(&mut out, 10);
        }
        assert!(out.iter().any(|&s| s != 0));
    }

    #[test]
    fn muting_and_volume_apply_to_one_speaker_only() {
        let enc = encode_tone(12);
        let heard = |mute1: bool, gain1: f32, mute2: bool| -> f32 {
            let mut m = Mixer::new().unwrap();
            m.set_speaker(1, mute1, gain1);
            m.set_speaker(2, mute2, 1.0);
            for (i, f) in enc.iter().enumerate().take(6) {
                m.push(1, (i * FRAME) as u32, f, i as u64 * 20);
            }
            let mut out = vec![0i16; FRAME];
            let mut peak = 0f32;
            for _ in 0..4 {
                m.pull(&mut out, 100);
                peak = peak.max(energy(&out));
            }
            peak
        };
        let normal = heard(false, 1.0, false);
        assert!(normal > 0.0);
        assert_eq!(heard(true, 1.0, false), 0.0, "a muted speaker is silent");
        assert!(heard(false, 0.5, false) < normal * 0.6, "half volume is clearly quieter");
        assert!(heard(false, 2.0, false) > normal * 1.5, "double volume is clearly louder");
        // muting speaker 2 changes nothing for speaker 1
        assert!((heard(false, 1.0, true) - normal).abs() < normal * 0.01);
    }

    #[test]
    fn talking_lists_recent_speakers_only() {
        let enc = encode_tone(2);
        let mut m = Mixer::new().unwrap();
        m.push(7, 0, &enc[0], 1000);
        m.push(3, 0, &enc[0], 1300);
        assert_eq!(m.talking(1350), vec![3, 7]);
        assert_eq!(m.talking(1500), vec![3]);
        assert!(m.talking(2000).is_empty());
    }
}
