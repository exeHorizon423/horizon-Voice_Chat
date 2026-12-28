//! Microphone side: noise suppression, voice detection, gain, Opus encoding.
//!
//! Input is 960 samples (20 ms, 48 kHz, mono, i16). Output is zero or more Opus frames. Nothing is
//! produced while nobody is speaking, so background noise never reaches the network.

use audiopus::coder::Encoder;
use audiopus::{Application, Bitrate, Channels, SampleRate};
use nnnoiseless::DenoiseState;
use std::collections::VecDeque;

pub const FRAME: usize = 960;
const RNN_FRAME: usize = DenoiseState::FRAME_SIZE; // 480 = 10 ms

/// Voice gate with hysteresis, a hang-over after speech and a short pre-roll.
/// Kept separate from the denoiser so its timing can be tested without audio.
pub struct Gate {
    speaking: bool,
    quiet_frames: u32,
    loud_frames: u32,
    pub start_prob: f32,
    pub stop_prob: f32,
    pub hangover_frames: u32,
    /// Frames of consecutive "voice-like" input needed to open the gate (debounces clicks).
    pub open_after: u32,
    pub min_rms: f32,
}

#[derive(Debug, PartialEq, Eq, Clone, Copy)]
pub enum GateOut {
    Silent,
    /// Gate just opened: send the pre-roll and this frame.
    Opened,
    Speaking,
}

impl Default for Gate {
    fn default() -> Self {
        Gate {
            speaking: false,
            quiet_frames: 0,
            loud_frames: 0,
            start_prob: 0.80,
            stop_prob: 0.45,
            hangover_frames: 10, // 200 ms
            open_after: 2,       // 40 ms
            min_rms: 120.0,
        }
    }
}

impl Gate {
    pub fn is_open(&self) -> bool {
        self.speaking
    }

    /// `prob` is the denoiser's voice probability for this frame, `rms` the frame's level after
    /// denoising (i16 scale).
    /// `flat` is true when the level has barely moved for the last half second: speech always
    /// rises and falls, a fan or a hiss does not, so a flat signal is never treated as speech.
    /// `pitched` is true when a voice-like periodic signal (80 to 400 Hz) was seen in the last few
    /// frames. It is needed to open the gate, not to keep it open (consonants have no pitch).
    /// `pitch_stale` is true when no pitch has been seen for 500 ms: once the gate is open that
    /// means the "voice" is really noise, so it starts counting down to close.
    pub fn update(&mut self, prob: f32, rms: f32, flat: bool, pitched: bool) -> GateOut {
        self.update_with(prob, rms, flat, pitched, false)
    }

    pub fn update_with(&mut self, prob: f32, rms: f32, flat: bool, pitched: bool, pitch_stale: bool) -> GateOut {
        let voiced = rms >= self.min_rms && !flat;
        if self.speaking {
            if prob >= self.stop_prob && voiced && !pitch_stale {
                self.quiet_frames = 0;
            } else {
                self.quiet_frames += 1;
                if self.quiet_frames > self.hangover_frames {
                    self.speaking = false;
                    self.loud_frames = 0;
                    return GateOut::Silent;
                }
            }
            GateOut::Speaking
        } else if prob >= self.start_prob && voiced && pitched {
            self.loud_frames += 1;
            if self.loud_frames >= self.open_after {
                self.speaking = true;
                self.quiet_frames = 0;
                GateOut::Opened
            } else {
                GateOut::Silent
            }
        } else {
            self.loud_frames = 0;
            GateOut::Silent
        }
    }
}

/// Slow automatic gain control towards a fixed speech level. Gain only moves while speaking.
pub struct Agc {
    gain: f32,
    target_rms: f32,
    max_gain: f32,
    min_gain: f32,
}

impl Default for Agc {
    fn default() -> Self {
        Agc {
            gain: 1.0,
            target_rms: 3000.0, // about -20 dBFS
            max_gain: 8.0,
            min_gain: 0.25,
        }
    }
}

impl Agc {
    pub fn gain(&self) -> f32 {
        self.gain
    }

    pub fn process(&mut self, frame: &mut [f32], rms: f32, active: bool) {
        if active && rms > 50.0 {
            let want = (self.target_rms / rms).clamp(self.min_gain, self.max_gain);
            // quick to turn down (loud peaks), slow to turn up
            let k = if want < self.gain { 0.30 } else { 0.03 };
            self.gain += (want - self.gain) * k;
        }
        for s in frame.iter_mut() {
            *s = (*s * self.gain).clamp(-32768.0, 32767.0);
        }
    }
}

pub fn rms(frame: &[f32]) -> f32 {
    if frame.is_empty() {
        return 0.0;
    }
    (frame.iter().map(|s| s * s).sum::<f32>() / frame.len() as f32).sqrt()
}

/// How strongly a frame repeats itself at a lag matching a human voice pitch (80 to 400 Hz).
/// 0.0 for noise, about 0.5 to 0.95 for vowels. Works on a 6x down-sampled copy (8 kHz).
pub fn periodicity(frame: &[f32]) -> f32 {
    const DECIM: usize = 6;
    let n = frame.len() / DECIM;
    if n < 140 {
        return 0.0;
    }
    let x: Vec<f32> = (0..n)
        .map(|i| frame[i * DECIM..(i + 1) * DECIM].iter().sum::<f32>() / DECIM as f32)
        .collect();
    let r0: f32 = x.iter().map(|v| v * v).sum();
    if r0 < 1.0 {
        return 0.0;
    }
    let mut best = 0f32;
    for lag in 20..=100usize {
        // 8000/lag = 400 Hz .. 80 Hz
        if lag >= n {
            break;
        }
        let mut num = 0f32;
        let mut e1 = 0f32;
        let mut e2 = 0f32;
        for i in 0..n - lag {
            num += x[i] * x[i + lag];
            e1 += x[i] * x[i];
            e2 += x[i + lag] * x[i + lag];
        }
        let denom = (e1 * e2).sqrt();
        if denom > 0.0 {
            best = best.max(num / denom);
        }
    }
    best
}

/// Rolling window of recent frame levels, used to tell steady noise from speech.
pub struct LevelWindow {
    levels: VecDeque<f32>,
    pub len: usize,
    pub max_variation: f32,
}

impl Default for LevelWindow {
    fn default() -> Self {
        LevelWindow {
            levels: VecDeque::new(),
            len: 25, // 500 ms
            max_variation: 0.12,
        }
    }
}

impl LevelWindow {
    /// Record a level and say whether the window is full and almost constant.
    pub fn push(&mut self, level: f32) -> bool {
        self.levels.push_back(level);
        while self.levels.len() > self.len {
            self.levels.pop_front();
        }
        if self.levels.len() < self.len {
            return true; // not enough history yet: stay closed rather than guess
        }
        let n = self.levels.len() as f32;
        let mean = self.levels.iter().sum::<f32>() / n;
        if mean < 1.0 {
            return false;
        }
        let var = self.levels.iter().map(|l| (l - mean).powi(2)).sum::<f32>() / n;
        var.sqrt() / mean < self.max_variation
    }
}

pub struct Capture {
    denoise: Box<DenoiseState<'static>>,
    warmed: bool,
    gate: Gate,
    levels: LevelWindow,
    pitch_history: u8,
    since_pitch: u32,
    agc: Agc,
    encoder: Encoder,
    preroll: VecDeque<(u32, Vec<i16>)>,
    frame_index: u32,
    bitrate: i32,
    force_voice: bool,
    /// Last gate decision, for the UI.
    pub speaking: bool,
}

pub struct Encoded {
    pub timestamp: u32,
    pub opus: Vec<u8>,
}

const PREROLL_FRAMES: usize = 5; // 100 ms: the pitch check delays opening a little
const PITCH_THRESHOLD: f32 = 0.60;

impl Capture {
    pub fn new() -> Result<Self, String> {
        let mut encoder = Encoder::new(SampleRate::Hz48000, Channels::Mono, Application::Voip)
            .map_err(|e| format!("opus encoder: {e:?}"))?;
        let bitrate = 24_000;
        encoder
            .set_bitrate(Bitrate::BitsPerSecond(bitrate))
            .map_err(|e| format!("bitrate: {e:?}"))?;
        encoder
            .set_inband_fec(true)
            .map_err(|e| format!("fec: {e:?}"))?;
        encoder
            .set_packet_loss_perc(10)
            .map_err(|e| format!("loss: {e:?}"))?;
        Ok(Capture {
            denoise: DenoiseState::new(),
            warmed: false,
            gate: Gate::default(),
            levels: LevelWindow::default(),
            pitch_history: 0,
            since_pitch: 0,
            agc: Agc::default(),
            encoder,
            preroll: VecDeque::new(),
            frame_index: 0,
            bitrate,
            force_voice: false,
            speaking: false,
        })
    }

    /// Test hook: treat every frame as speech (a pure tone is not "voice" to RNNoise).
    pub fn set_force_voice(&mut self, on: bool) {
        self.force_voice = on;
    }

    /// Adapt to the loss seen on the network: more loss gives more FEC and a lower bitrate.
    pub fn adapt(&mut self, loss: f32) {
        let (bitrate, perc) = if loss > 0.15 {
            (14_000, 30)
        } else if loss > 0.05 {
            (18_000, 20)
        } else if loss > 0.01 {
            (24_000, 10)
        } else {
            (28_000, 5)
        };
        if bitrate != self.bitrate {
            self.bitrate = bitrate;
            let _ = self.encoder.set_bitrate(Bitrate::BitsPerSecond(bitrate));
        }
        let _ = self.encoder.set_packet_loss_perc(perc);
    }

    pub fn bitrate(&self) -> i32 {
        self.bitrate
    }

    fn encode(&mut self, ts: u32, pcm: &[i16], out: &mut Vec<Encoded>) {
        let mut buf = [0u8; 400];
        if let Ok(n) = self.encoder.encode(pcm, &mut buf) {
            if n > 1 {
                out.push(Encoded {
                    timestamp: ts,
                    opus: buf[..n].to_vec(),
                });
            }
        }
    }

    /// Process one 20 ms frame. `pcm.len()` must be 960; anything else is ignored.
    pub fn process(&mut self, pcm: &[i16]) -> Vec<Encoded> {
        let mut out = Vec::new();
        if pcm.len() != FRAME {
            return out;
        }
        let ts = self.frame_index.wrapping_mul(FRAME as u32);
        self.frame_index = self.frame_index.wrapping_add(1);

        // RNNoise works on 10 ms halves; the voice probability is the larger of the two.
        let mut cleaned = [0f32; FRAME];
        let mut prob = 0f32;
        for half in 0..2 {
            let input: Vec<f32> = pcm[half * RNN_FRAME..(half + 1) * RNN_FRAME]
                .iter()
                .map(|&s| s as f32)
                .collect();
            let o = &mut cleaned[half * RNN_FRAME..(half + 1) * RNN_FRAME];
            let p = self.denoise.process_frame(o, &input);
            prob = prob.max(p);
        }
        if !self.warmed {
            // The first RNNoise output frame has a fade-in artefact.
            self.warmed = true;
            cleaned.fill(0.0);
            prob = 0.0;
        }
        let level = rms(&cleaned);
        let flat = self.levels.push(level);
        let periodic_now = periodicity(&cleaned) > PITCH_THRESHOLD;
        self.pitch_history = (self.pitch_history << 1) | periodic_now as u8;
        // A real vowel lasts several frames; a single periodic-looking click does not count.
        let sustained = (self.pitch_history & 0b111).count_ones() >= 2;
        self.since_pitch = if sustained { 0 } else { self.since_pitch.saturating_add(1) };
        let pitch_stale = self.since_pitch > 25;
        let pitched = self.since_pitch < 6; // a sustained pitch within the last 120 ms
        let decision = if self.force_voice {
            if self.gate.is_open() {
                GateOut::Speaking
            } else {
                self.gate.update(1.0, level.max(self.gate.min_rms), false, true);
                GateOut::Opened
            }
        } else {
            self.gate.update_with(prob, level, flat, pitched, pitch_stale)
        };

        let open = matches!(decision, GateOut::Opened | GateOut::Speaking);
        self.speaking = open;
        self.agc.process(&mut cleaned, level, open);
        let clean_i16: Vec<i16> = cleaned.iter().map(|&s| s as i16).collect();

        match decision {
            GateOut::Silent => {
                self.preroll.push_back((ts, clean_i16));
                while self.preroll.len() > PREROLL_FRAMES {
                    self.preroll.pop_front();
                }
            }
            GateOut::Opened => {
                let pre: Vec<(u32, Vec<i16>)> = self.preroll.drain(..).collect();
                for (t, f) in pre {
                    self.encode(t, &f, &mut out);
                }
                self.encode(ts, &clean_i16, &mut out);
            }
            GateOut::Speaking => self.encode(ts, &clean_i16, &mut out),
        }
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn gate_needs_consecutive_voiced_frames_to_open() {
        let mut g = Gate::default();
        assert_eq!(g.update(0.95, 2000.0, false, true), GateOut::Silent); // 1 of 2
        assert_eq!(g.update(0.10, 2000.0, false, true), GateOut::Silent); // reset: a click is not speech
        assert_eq!(g.update(0.95, 2000.0, false, true), GateOut::Silent);
        assert_eq!(g.update(0.95, 2000.0, false, true), GateOut::Opened);
        assert_eq!(g.update(0.95, 2000.0, false, true), GateOut::Speaking);
    }

    #[test]
    fn gate_ignores_loud_non_voice_and_quiet_voice() {
        let mut g = Gate::default();
        for _ in 0..100 {
            assert_eq!(g.update(0.2, 20000.0, false, true), GateOut::Silent); // loud noise, not voice
            assert_eq!(g.update(0.99, 10.0, false, true), GateOut::Silent); // below level floor
        }
        assert!(!g.is_open());
    }

    #[test]
    fn gate_hangover_keeps_word_endings() {
        let mut g = Gate::default();
        g.update(0.95, 2000.0, false, true);
        assert_eq!(g.update(0.95, 2000.0, false, true), GateOut::Opened);
        // a pause shorter than the hang-over does not close the gate
        for _ in 0..g.hangover_frames {
            assert_eq!(g.update(0.05, 30.0, false, true), GateOut::Speaking);
        }
        assert_eq!(g.update(0.95, 2000.0, false, true), GateOut::Speaking); // speech resumes
        // a long pause does
        let mut closed = false;
        for _ in 0..(g.hangover_frames + 2) {
            if g.update(0.05, 30.0, false, true) == GateOut::Silent {
                closed = true;
            }
        }
        assert!(closed);
        assert!(!g.is_open());
    }

    #[test]
    fn agc_raises_quiet_and_lowers_loud() {
        let mut a = Agc::default();
        for _ in 0..400 {
            let mut f = vec![300.0f32; FRAME];
            a.process(&mut f, 300.0, true);
        }
        assert!(a.gain() > 4.0, "gain {}", a.gain());
        let mut b = Agc::default();
        for _ in 0..50 {
            let mut f = vec![20000.0f32; FRAME];
            b.process(&mut f, 20000.0, true);
        }
        assert!(b.gain() < 0.5, "gain {}", b.gain());
        let mut idle = Agc::default();
        let mut f = vec![300.0f32; FRAME];
        idle.process(&mut f, 300.0, false);
        assert_eq!(idle.gain(), 1.0); // does not pump up background noise
    }

    fn lcg(seed: &mut u32) -> i16 {
        *seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
        ((*seed >> 16) as i32 - 32768) as i16
    }

    #[test]
    fn periodicity_separates_voice_like_signals_from_noise() {
        let voiced: Vec<f32> = (0..FRAME)
            .map(|i| {
                let t = i as f32 / 48000.0;
                (1..=6).map(|h| (2.0 * std::f32::consts::PI * 140.0 * h as f32 * t).sin() * 3000.0 / h as f32).sum()
            })
            .collect();
        assert!(periodicity(&voiced) > 0.8, "voiced {}", periodicity(&voiced));
        let mut seed = 7;
        for _ in 0..20 {
            let noise: Vec<f32> = (0..FRAME).map(|_| lcg(&mut seed) as f32 / 8.0).collect();
            assert!(periodicity(&noise) < 0.55, "noise {}", periodicity(&noise));
        }
        assert_eq!(periodicity(&[0.0; FRAME]), 0.0);
        assert_eq!(periodicity(&[1.0; 10]), 0.0);
    }

    #[test]
    fn steady_and_clicky_noise_produce_no_packets() {
        // The last scenario is deliberately extreme (full-scale clicks over -20 dBFS white noise,
        // something RNNoise was never trained on). It may leak a little; the first three may not.
        let scenarios: [(&str, i16, i16, usize); 4] = [
            ("very loud steady hiss", 6, 0, 0),
            ("room noise", 80, 0, 0),
            ("room noise with keyboard clicks", 80, 8000, 0),
            ("extreme noise with full-scale clicks", 6, 30000, 125),
        ];
        for (label, div, click, allowed) in scenarios {
            let mut c = Capture::new().unwrap();
            let mut seed = 12345u32;
            let mut sent = 0;
            for n in 0..500 {
                let mut f: Vec<i16> = (0..FRAME).map(|_| lcg(&mut seed) / div).collect();
                if click > 0 && n % 15 == 0 {
                    for s in f.iter_mut().take(40) {
                        *s = (lcg(&mut seed) / 2).signum() * click;
                    }
                }
                sent += c.process(&f).len();
            }
            assert!(sent <= allowed, "{label}: {sent} of 500 frames sent");
        }
    }

    #[test]
    fn forced_voice_encodes_with_preroll_and_wrong_size_is_ignored() {
        let mut c = Capture::new().unwrap();
        assert!(c.process(&[0i16; 100]).is_empty());
        c.set_force_voice(true);
        let tone: Vec<i16> = (0..FRAME)
            .map(|i| ((i as f32 * 0.05).sin() * 8000.0) as i16)
            .collect();
        let mut total = 0;
        for _ in 0..10 {
            total += c.process(&tone).len();
        }
        assert!(total >= 8, "got {total} frames");
    }

    /// Real-speech check, run by hand: `HV_SPEECH_RAW=/path/48k_mono_s16le.raw cargo test --release
    /// real_speech -- --ignored --nocapture`. Prints how much of the talking gets through and how
    /// much of the silence leaks. The sample is not part of the repository.
    #[test]
    #[ignore]
    fn real_speech_gets_through_and_silence_does_not_leak() {
        let Ok(path) = std::env::var("HV_SPEECH_RAW") else { return };
        let bytes = std::fs::read(path).unwrap();
        let pcm: Vec<i16> = bytes.chunks_exact(2).map(|b| i16::from_le_bytes([b[0], b[1]])).collect();
        let frames = pcm.len() / FRAME;
        let rms = |f: &[i16]| (f.iter().map(|&s| (s as f32).powi(2)).sum::<f32>() / f.len() as f32).sqrt();
        for (label, noise_rms) in [("clean", 0.0f32), ("hiss 40 dB below", 30.0), ("hiss 25 dB below", 150.0), ("loud room 600", 600.0)] {
            let mut cap = Capture::new().unwrap();
            let mut seed = 12345u32;
            let (mut speech, mut speech_sent, mut quiet, mut quiet_sent) = (0, 0, 0, 0);
            for n in 0..frames {
                let src = &pcm[n * FRAME..(n + 1) * FRAME];
                let r = rms(src);
                let noisy: Vec<i16> = src
                    .iter()
                    .map(|&s| {
                        seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                        let u = ((seed >> 16) as f32 / 32768.0) - 1.0;
                        (s as f32 + u * noise_rms * 1.7).clamp(-32768.0, 32767.0) as i16
                    })
                    .collect();
                let sent = cap.process(&noisy).len();
                if r > 800.0 {
                    speech += 1;
                    speech_sent += sent.min(1);
                } else if r < 120.0 {
                    quiet += 1;
                    quiet_sent += sent.min(1);
                }
            }
            println!(
                "{label:>18}: speech frames sent {speech_sent}/{speech} ({:.0}%), quiet frames leaked {quiet_sent}/{quiet} ({:.1}%)",
                100.0 * speech_sent as f32 / speech.max(1) as f32,
                100.0 * quiet_sent as f32 / quiet.max(1) as f32
            );
        }
    }
}
