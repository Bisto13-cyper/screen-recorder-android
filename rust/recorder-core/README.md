# recorder-core (Rust)

Native helpers for the screen recorder, exposed to Kotlin as
`com.bisto.screenrecorder.NativeCore` via JNI. Build all ABIs with
`scripts/build-rust.sh` (copies `librecorder_core.so` into
`app/src/main/jniLibs/<abi>/`, which is gitignored). Host tests:
`cargo test` in this directory.

```kotlin
package com.bisto.screenrecorder

object NativeCore {
    init { System.loadLibrary("recorder_core") }

    /** Mix two PCM16 streams with gains; soft-clipped, length = max of inputs. */
    external fun mixPcm(a: ShortArray, b: ShortArray, gainA: Float, gainB: Float): ShortArray

    /** RMS level, 0.0..1.0. */
    external fun levelRms(samples: ShortArray): Float

    /** Peak level, 0.0..1.0. */
    external fun levelPeak(samples: ShortArray): Float

    /** Estimated file size in bytes for a duration and video/audio bitrates. */
    external fun estimateBytes(durationSec: Double, videoBps: Long, audioBps: Long): Long

    /** Recommended video bitrate (bps); quality 0=low, 1=medium, 2=high. 0 if input invalid. */
    external fun recommendedBitrate(width: Int, height: Int, fps: Int, quality: Int): Int

    /** Make a name safe as a single file name; never empty ("recording" fallback). */
    external fun sanitizeFilename(name: String): String
}
```

`mixPcm`/`sanitizeFilename` return `null` only on a JNI allocation/lookup
error, so Kotlin callers should treat the result as nullable at the boundary
if they want to be strict (declare them `ShortArray?` / `String?`).
