//! JNI entry points for `dev.horizonvoice.app.NativeCore` (declared `@JvmStatic external`).
//!
//! Every function catches panics and bad handles: a bug here must degrade voice, never crash the app.

use jni::objects::{JClass, JShortArray, JString};
use jni::sys::{jboolean, jfloat, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::panic::{catch_unwind, AssertUnwindSafe};

use crate::capture::FRAME;
use crate::engine::Engine;

fn engine<'a>(h: jlong) -> Option<&'a Engine> {
    if h == 0 {
        None
    } else {
        // SAFETY: `h` came from `nativeCreate` (Box::into_raw) and is only freed by `nativeDestroy`,
        // which the Kotlin side calls after the audio threads have stopped.
        Some(unsafe { &*(h as *const Engine) })
    }
}

fn guarded<T>(default: T, f: impl FnOnce() -> T) -> T {
    catch_unwind(AssertUnwindSafe(f)).unwrap_or(default)
}

#[no_mangle]
pub extern "system" fn Java_dev_horizonvoice_app_NativeCore_nativeCreate(
    _env: JNIEnv,
    _class: JClass,
) -> jlong {
    guarded(0, || match Engine::new() {
        Ok(e) => Box::into_raw(Box::new(e)) as jlong,
        Err(_) => 0,
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_horizonvoice_app_NativeCore_nativeStart(
    mut env: JNIEnv,
    _class: JClass,
    h: jlong,
    host: JString,
    udp_port: jint,
    session: jint,
    key_b64: JString,
) -> jboolean {
    use base64::Engine as _;
    let host: String = match env.get_string(&host) {
        Ok(s) => s.into(),
        Err(_) => return JNI_FALSE,
    };
    let key_b64: String = match env.get_string(&key_b64) {
        Ok(s) => s.into(),
        Err(_) => return JNI_FALSE,
    };
    guarded(JNI_FALSE, || {
        let Some(e) = engine(h) else { return JNI_FALSE };
        let Ok(raw) = base64::engine::general_purpose::STANDARD.decode(key_b64.trim()) else {
            return JNI_FALSE;
        };
        let Ok(key) = <[u8; 32]>::try_from(raw.as_slice()) else {
            return JNI_FALSE;
        };
        if !(1..=65535).contains(&udp_port) {
            return JNI_FALSE;
        }
        if e.start(&host, udp_port as u16, session as u32, &key).is_ok() {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_horizonvoice_app_NativeCore_nativePushCapture(
    env: JNIEnv,
    _class: JClass,
    h: jlong,
    pcm: JShortArray,
    len: jint,
) {
    if len as usize != FRAME {
        return;
    }
    let mut buf = [0i16; FRAME];
    if env.get_short_array_region(&pcm, 0, &mut buf).is_err() {
        return;
    }
    guarded((), || {
        if let Some(e) = engine(h) {
            e.push_capture(&buf);
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_horizonvoice_app_NativeCore_nativePullPlayback(
    env: JNIEnv,
    _class: JClass,
    h: jlong,
    out: JShortArray,
    len: jint,
) -> jboolean {
    if len as usize != FRAME {
        return JNI_FALSE;
    }
    let mut buf = [0i16; FRAME];
    let playing = guarded(false, || match engine(h) {
        Some(e) => e.pull_playback(&mut buf),
        None => false,
    });
    if env.set_short_array_region(&out, 0, &buf).is_err() {
        return JNI_FALSE;
    }
    if playing {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_horizonvoice_app_NativeCore_nativeSetSpeaker(
    _env: JNIEnv,
    _class: JClass,
    h: jlong,
    slot: jint,
    muted: jboolean,
    gain: jfloat,
) {
    guarded((), || {
        if let Some(e) = engine(h) {
            if (0..=255).contains(&slot) {
                e.set_speaker(slot as u8, muted != JNI_FALSE, gain);
            }
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_horizonvoice_app_NativeCore_nativeSetMuted(
    _env: JNIEnv,
    _class: JClass,
    h: jlong,
    muted: jboolean,
) {
    guarded((), || {
        if let Some(e) = engine(h) {
            e.set_muted(muted != JNI_FALSE);
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_horizonvoice_app_NativeCore_nativeSetInCall(
    _env: JNIEnv,
    _class: JClass,
    h: jlong,
    in_call: jboolean,
) {
    guarded((), || {
        if let Some(e) = engine(h) {
            e.set_in_call(in_call != JNI_FALSE);
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_horizonvoice_app_NativeCore_nativeStats(
    env: JNIEnv,
    _class: JClass,
    h: jlong,
) -> jstring {
    let json = guarded(String::from("{}"), || match engine(h) {
        Some(e) => e.stats_json(),
        None => String::from("{}"),
    });
    match env.new_string(json) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_horizonvoice_app_NativeCore_nativeStop(
    _env: JNIEnv,
    _class: JClass,
    h: jlong,
) {
    guarded((), || {
        if let Some(e) = engine(h) {
            e.stop();
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_horizonvoice_app_NativeCore_nativeDestroy(
    _env: JNIEnv,
    _class: JClass,
    h: jlong,
) {
    if h != 0 {
        guarded((), || {
            // SAFETY: see `engine`; after this call the handle is dead and Kotlin zeroes it.
            drop(unsafe { Box::from_raw(h as *mut Engine) });
        });
    }
}
