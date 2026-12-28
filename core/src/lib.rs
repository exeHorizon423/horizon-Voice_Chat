//! Horizon Voice core: noise suppression, voice detection, Opus, jitter buffer and the encrypted
//! UDP transport. The Android app loads this as `libhorizon_voice_jni.so`.

pub mod capture;
pub mod engine;
pub mod jni;
pub mod playback;
pub mod wire;
