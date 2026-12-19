//! Native helpers for the Android screen recorder.
//!
//! Pure functions (host-testable) plus JNI exports for the Kotlin class
//! `com.bisto.screenrecorder.NativeCore`:
//!
//! ```kotlin
//! package com.bisto.screenrecorder
//!
//! object NativeCore {
//!     init { System.loadLibrary("recorder_core") }
//!     external fun mixPcm(a: ShortArray, b: ShortArray, gainA: Float, gainB: Float): ShortArray
//!     external fun levelRms(samples: ShortArray): Float
//!     external fun levelPeak(samples: ShortArray): Float
//!     external fun estimateBytes(durationSec: Double, videoBps: Long, audioBps: Long): Long
//!     external fun recommendedBitrate(width: Int, height: Int, fps: Int, quality: Int): Int
//!     external fun sanitizeFilename(name: String): String
//! }
//! ```
//!
//! If `NativeCore` is a regular `class` instead of an `object`, the JNI
//! symbol names still match (the second JNI argument is then the instance
//! rather than the class, which these exports ignore).

// ---------------------------------------------------------------------------
// Pure functions
// ---------------------------------------------------------------------------

/// Soft-clip a single mixed sample (in i16 amplitude units) into i16 range.
///
/// Linear up to 90% of full scale; above that a tanh knee compresses
/// asymptotically toward full scale, so loud mixes saturate smoothly
/// instead of wrapping or hard-clipping.
fn soft_clip(x: f32) -> i16 {
    const MAX: f32 = i16::MAX as f32; // 32767
    const KNEE: f32 = MAX * 0.9;
    if !x.is_finite() {
        return 0;
    }
    let ax = x.abs();
    let y = if ax <= KNEE {
        x
    } else {
        let over = (ax - KNEE) / (MAX - KNEE);
        x.signum() * (KNEE + (MAX - KNEE) * over.tanh())
    };
    y.round().clamp(i16::MIN as f32, MAX) as i16
}

/// Mix two PCM i16 streams sample-by-sample with per-stream gains.
///
/// Output length is `max(a.len(), b.len())`; the shorter stream is treated
/// as silence past its end. Non-finite gains are treated as 0. The result
/// is soft-clipped (see [`soft_clip`]), so it never wraps around.
pub fn mix_pcm_i16(a: &[i16], b: &[i16], gain_a: f32, gain_b: f32) -> Vec<i16> {
    let ga = if gain_a.is_finite() { gain_a } else { 0.0 };
    let gb = if gain_b.is_finite() { gain_b } else { 0.0 };
    let len = a.len().max(b.len());
    let mut out = Vec::with_capacity(len);
    for i in 0..len {
        let sa = a.get(i).copied().unwrap_or(0) as f32;
        let sb = b.get(i).copied().unwrap_or(0) as f32;
        out.push(soft_clip(sa * ga + sb * gb));
    }
    out
}

/// RMS level of PCM i16 samples, normalized to `0.0..=1.0`
/// (1.0 = full-scale sine would read ~0.707; full-scale square reads 1.0).
/// Empty input returns 0.0.
pub fn rms_level(samples: &[i16]) -> f32 {
    if samples.is_empty() {
        return 0.0;
    }
    let sum_sq: f64 = samples
        .iter()
        .map(|&s| {
            let v = s as f64 / 32768.0;
            v * v
        })
        .sum();
    (sum_sq / samples.len() as f64).sqrt() as f32
}

/// Peak level of PCM i16 samples, normalized to `0.0..=1.0`.
/// Empty input returns 0.0.
pub fn peak_level(samples: &[i16]) -> f32 {
    samples
        .iter()
        .map(|&s| (s as f32).abs() / 32768.0)
        .fold(0.0f32, f32::max)
}

/// Estimated file size in bytes for `duration_sec` seconds at the given
/// video + audio bitrates (bits per second). Rounds up; saturates instead
/// of overflowing. Negative/NaN durations return 0.
pub fn estimate_bytes(duration_sec: f64, video_bps: u64, audio_bps: u64) -> u64 {
    if !duration_sec.is_finite() || duration_sec <= 0.0 {
        return 0;
    }
    let total_bps = video_bps.saturating_add(audio_bps) as f64;
    let bytes = duration_sec * total_bps / 8.0;
    if bytes >= u64::MAX as f64 {
        u64::MAX
    } else {
        bytes.ceil() as u64
    }
}

/// Recommended video bitrate (bits per second) for a resolution / frame
/// rate / quality tier (`quality`: 0 = low, 1 = medium, 2 = high; values
/// outside that range are clamped).
///
/// Based on bits-per-pixel-per-frame (0.08 / 0.14 / 0.22), rounded to the
/// nearest 100 kbit/s and clamped to 400 kbit/s..=100 Mbit/s. The cap was
/// raised from 50 Mbit/s so 4K30/60 is not starved (4K60 high wants
/// ~110 Mbit/s by the raw formula and lands on the cap). Above 60 fps,
/// temporal redundancy means extra frames need fewer bits, so fps is
/// discounted (90 -> 78 effective, 120 -> 96) instead of scaling linearly;
/// 4K120 therefore also lands on the cap rather than asking for ~220.
/// Returns 0 for non-positive width/height/fps.
pub fn recommended_bitrate(width: i32, height: i32, fps: i32, quality: i32) -> i32 {
    if width <= 0 || height <= 0 || fps <= 0 {
        return 0;
    }
    let bpp = match quality.clamp(0, 2) {
        0 => 0.08f64,
        1 => 0.14,
        _ => 0.22,
    };
    let fps = fps.clamp(1, 120) as f64;
    let effective_fps = if fps <= 60.0 { fps } else { 60.0 + (fps - 60.0) * 0.6 };
    let raw = width as f64 * height as f64 * effective_fps * bpp;
    let rounded = (raw / 100_000.0).round() * 100_000.0;
    rounded.clamp(400_000.0, 100_000_000.0) as i32
}

/// Make a user-supplied name safe to use as a single file name.
///
/// Keeps Unicode alphanumerics plus `.`, `_`, `-`; every other character
/// (path separators, spaces, control chars, shell/glob metacharacters, …)
/// becomes `_`, runs of `_` collapse to one, and leading/trailing dots and
/// underscores are trimmed. The result is capped at 128 chars. An empty or
/// all-punctuation result becomes `"recording"`.
pub fn sanitize_filename(name: &str) -> String {
    let mut out = String::with_capacity(name.len().min(128));
    let mut last_was_underscore = false;
    for ch in name.trim().chars() {
        let keep = ch.is_alphanumeric() || matches!(ch, '.' | '_' | '-');
        let c = if keep { ch } else { '_' };
        if c == '_' {
            if last_was_underscore {
                continue;
            }
            last_was_underscore = true;
        } else {
            last_was_underscore = false;
        }
        out.push(c);
        if out.chars().count() >= 128 {
            break;
        }
    }
    let trimmed = out.trim_matches(|c| c == '.' || c == '_').to_string();
    if trimmed.is_empty() || trimmed.chars().all(|c| c == '.') {
        "recording".to_string()
    } else {
        trimmed
    }
}

// ---------------------------------------------------------------------------
// JNI exports: com.bisto.screenrecorder.NativeCore
// ---------------------------------------------------------------------------

mod jni_exports {
    use super::*;
    use jni::objects::{JClass, JShortArray, JString};
    use jni::sys::{jdouble, jfloat, jint, jlong, jshortArray, jstring};
    use jni::JNIEnv;
    use std::ptr;

    fn read_short_array(env: &JNIEnv, array: &JShortArray) -> Option<Vec<i16>> {
        if array.is_null() {
            return Some(Vec::new());
        }
        let len = env.get_array_length(array).ok()?;
        if len <= 0 {
            return Some(Vec::new());
        }
        let mut buf = vec![0i16; len as usize];
        env.get_short_array_region(array, 0, &mut buf).ok()?;
        Some(buf)
    }

    /// `external fun mixPcm(a: ShortArray, b: ShortArray, gainA: Float, gainB: Float): ShortArray`
    /// Returns null on JNI error.
    #[no_mangle]
    pub extern "system" fn Java_com_bisto_screenrecorder_NativeCore_mixPcm(
        env: JNIEnv,
        _class: JClass,
        a: JShortArray,
        b: JShortArray,
        gain_a: jfloat,
        gain_b: jfloat,
    ) -> jshortArray {
        let (Some(a), Some(b)) = (read_short_array(&env, &a), read_short_array(&env, &b)) else {
            return ptr::null_mut();
        };
        let mixed = mix_pcm_i16(&a, &b, gain_a, gain_b);
        let Ok(out) = env.new_short_array(mixed.len() as i32) else {
            return ptr::null_mut();
        };
        if env.set_short_array_region(&out, 0, &mixed).is_err() {
            return ptr::null_mut();
        }
        out.into_raw()
    }

    /// `external fun levelRms(samples: ShortArray): Float` (0.0..=1.0)
    #[no_mangle]
    pub extern "system" fn Java_com_bisto_screenrecorder_NativeCore_levelRms(
        env: JNIEnv,
        _class: JClass,
        samples: JShortArray,
    ) -> jfloat {
        match read_short_array(&env, &samples) {
            Some(s) => rms_level(&s),
            None => 0.0,
        }
    }

    /// `external fun levelPeak(samples: ShortArray): Float` (0.0..=1.0)
    #[no_mangle]
    pub extern "system" fn Java_com_bisto_screenrecorder_NativeCore_levelPeak(
        env: JNIEnv,
        _class: JClass,
        samples: JShortArray,
    ) -> jfloat {
        match read_short_array(&env, &samples) {
            Some(s) => peak_level(&s),
            None => 0.0,
        }
    }

    /// `external fun estimateBytes(durationSec: Double, videoBps: Long, audioBps: Long): Long`
    #[no_mangle]
    pub extern "system" fn Java_com_bisto_screenrecorder_NativeCore_estimateBytes(
        _env: JNIEnv,
        _class: JClass,
        duration_sec: jdouble,
        video_bps: jlong,
        audio_bps: jlong,
    ) -> jlong {
        estimate_bytes(
            duration_sec,
            video_bps.max(0) as u64,
            audio_bps.max(0) as u64,
        ) as jlong
    }

    /// `external fun recommendedBitrate(width: Int, height: Int, fps: Int, quality: Int): Int`
    #[no_mangle]
    pub extern "system" fn Java_com_bisto_screenrecorder_NativeCore_recommendedBitrate(
        _env: JNIEnv,
        _class: JClass,
        width: jint,
        height: jint,
        fps: jint,
        quality: jint,
    ) -> jint {
        recommended_bitrate(width, height, fps, quality)
    }

    /// `external fun sanitizeFilename(name: String): String`
    /// Returns null on JNI error.
    #[no_mangle]
    pub extern "system" fn Java_com_bisto_screenrecorder_NativeCore_sanitizeFilename(
        mut env: JNIEnv,
        _class: JClass,
        name: JString,
    ) -> jstring {
        if name.is_null() {
            return ptr::null_mut();
        }
        let Ok(java_str) = env.get_string(&name) else {
            return ptr::null_mut();
        };
        let input: String = java_str.to_string_lossy().into_owned();
        match env.new_string(sanitize_filename(&input)) {
            Ok(s) => s.into_raw(),
            Err(_) => ptr::null_mut(),
        }
    }
}

// ---------------------------------------------------------------------------
// Tests
// ---------------------------------------------------------------------------

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn mix_basic_and_gains() {
        assert_eq!(mix_pcm_i16(&[1000, -1000], &[500, 500], 1.0, 1.0), vec![1500, -500]);
        assert_eq!(mix_pcm_i16(&[1000], &[1000], 0.5, 0.25), vec![750]);
        assert_eq!(mix_pcm_i16(&[1000], &[1000], 0.0, 0.0), vec![0]);
    }

    #[test]
    fn mix_unequal_lengths_and_empty() {
        assert_eq!(mix_pcm_i16(&[100, 200, 300], &[50], 1.0, 1.0), vec![150, 200, 300]);
        assert_eq!(mix_pcm_i16(&[], &[7, -7], 1.0, 2.0), vec![14, -14]);
        assert!(mix_pcm_i16(&[], &[], 1.0, 1.0).is_empty());
    }

    #[test]
    fn mix_soft_clips_without_wrapping() {
        let out = mix_pcm_i16(&[30_000, -30_000, i16::MAX], &[30_000, -30_000, i16::MAX], 1.0, 1.0);
        assert!(out[0] > 30_000 && out[0] <= i16::MAX, "got {}", out[0]);
        assert!(out[1] < -30_000 && out[1] >= i16::MIN, "got {}", out[1]);
        assert!(out[2] <= i16::MAX && out[2] > 30_000);
        // Below the knee the mix is exact/linear.
        assert_eq!(mix_pcm_i16(&[10_000], &[10_000], 1.0, 1.0), vec![20_000]);
        // Non-finite gains are silence, not garbage.
        assert_eq!(mix_pcm_i16(&[1000], &[1000], f32::NAN, f32::INFINITY), vec![0]);
    }

    #[test]
    fn rms_and_peak() {
        assert_eq!(rms_level(&[]), 0.0);
        assert_eq!(peak_level(&[]), 0.0);
        assert!((rms_level(&[0, 0, 0])).abs() < 1e-6);
        // Full-scale square wave: RMS == peak == ~1.0
        assert!((rms_level(&[i16::MAX, i16::MIN]) - 1.0).abs() < 0.001);
        assert!((peak_level(&[100, -16384, 50]) - 0.5).abs() < 1e-6);
        assert!((peak_level(&[i16::MIN]) - 1.0).abs() < 1e-6);
        // Half-scale constant: RMS 0.5
        assert!((rms_level(&[16384, 16384]) - 0.5).abs() < 1e-6);
    }

    #[test]
    fn estimate_bytes_cases() {
        // 60 s at 8 Mbit/s video + 128 kbit/s audio = 60*8_128_000/8
        assert_eq!(estimate_bytes(60.0, 8_000_000, 128_000), 60_960_000);
        assert_eq!(estimate_bytes(0.0, 8_000_000, 128_000), 0);
        assert_eq!(estimate_bytes(-5.0, 8_000_000, 0), 0);
        assert_eq!(estimate_bytes(f64::NAN, 8_000_000, 0), 0);
        assert_eq!(estimate_bytes(1.0, 8, 0), 1);
        assert_eq!(estimate_bytes(0.5, 8, 0), 1); // rounds up
        assert_eq!(estimate_bytes(1e30, u64::MAX, u64::MAX), u64::MAX); // saturates
    }

    #[test]
    fn recommended_bitrate_cases() {
        // 1080p30: low 5.0M, medium 8.7M, high 13.7M (rounded to 100k)
        assert_eq!(recommended_bitrate(1920, 1080, 30, 0), 5_000_000);
        assert_eq!(recommended_bitrate(1920, 1080, 30, 1), 8_700_000);
        assert_eq!(recommended_bitrate(1920, 1080, 30, 2), 13_700_000);
        // 720p30 medium
        assert_eq!(recommended_bitrate(1280, 720, 30, 1), 3_900_000);
        // Quality clamps, fps clamps, floor/ceiling apply
        assert_eq!(recommended_bitrate(1920, 1080, 30, 99), recommended_bitrate(1920, 1080, 30, 2));
        assert_eq!(recommended_bitrate(320, 240, 15, 0), 400_000);
        assert_eq!(recommended_bitrate(7680, 4320, 120, 2), 100_000_000);
        // 4K scaling: 30 fps high is uncapped (~54.7M), 60/120 hit the cap
        // instead of the old 50M ceiling that starved 4K.
        assert_eq!(recommended_bitrate(3840, 2160, 30, 2), 54_700_000);
        assert_eq!(recommended_bitrate(3840, 2160, 60, 2), 100_000_000);
        assert_eq!(recommended_bitrate(3840, 2160, 120, 2), 100_000_000);
        assert_eq!(recommended_bitrate(3840, 2160, 60, 1), 69_700_000);
        // >60 fps is discounted, not linear: 1080p120 high uses 96
        // effective fps (~43.8M), less than double the 60 fps value.
        assert_eq!(recommended_bitrate(1920, 1080, 120, 2), 43_800_000);
        assert!(recommended_bitrate(1920, 1080, 120, 2)
            < 2 * recommended_bitrate(1920, 1080, 60, 2));
        assert!(recommended_bitrate(1920, 1080, 90, 2)
            > recommended_bitrate(1920, 1080, 60, 2));
        // Invalid input
        assert_eq!(recommended_bitrate(0, 1080, 30, 1), 0);
        assert_eq!(recommended_bitrate(1920, -1, 30, 1), 0);
        assert_eq!(recommended_bitrate(1920, 1080, 0, 1), 0);
        // Monotonic in quality and fps
        assert!(recommended_bitrate(1920, 1080, 60, 1) > recommended_bitrate(1920, 1080, 30, 1));
    }

    #[test]
    fn sanitize_filename_cases() {
        assert_eq!(sanitize_filename("My Recording 2026.mp4"), "My_Recording_2026.mp4");
        assert_eq!(sanitize_filename("../../etc/passwd"), "etc_passwd");
        assert_eq!(sanitize_filename("a/b\\c:d*e?f\"g<h>i|j"), "a_b_c_d_e_f_g_h_i_j");
        assert_eq!(sanitize_filename("  spaced  name  "), "spaced_name");
        assert_eq!(sanitize_filename(""), "recording");
        assert_eq!(sanitize_filename("..."), "recording");
        assert_eq!(sanitize_filename("///"), "recording");
        assert_eq!(sanitize_filename(".hidden.mp4"), "hidden.mp4");
        assert_eq!(sanitize_filename("already-fine_name.mp4"), "already-fine_name.mp4");
        let long = "x".repeat(300);
        assert!(sanitize_filename(&long).chars().count() <= 128);
    }
}
