//! Inti Rust Darkness Recorder.
//!
//! Tugasnya sempit dan disengaja: menghitung ukuran video + bitrate yang
//! aman untuk HP low-end. Rekaman layarnya sendiri memakai MediaProjection
//! Android (satu-satunya jalur resmi), jadi tidak ada frame yang disalin
//! lewat Rust dan encoder hardware HP yang bekerja.
//!
//! Tanpa dependency: JNI ditulis manual supaya .so tetap sangat kecil.

use std::ffi::c_void;

/// Hitung (lebar, tinggi, bitrate) untuk target sisi terpendek `target`
/// (480 / 720 / 1080). Tidak pernah upscale melebihi layar asli, dan
/// lebar/tinggi selalu genap karena encoder H.264 membutuhkannya.
pub fn config(screen_w: i32, screen_h: i32, target: i32) -> (i32, i32, i32) {
    let (sw, sh) = if screen_w > 0 && screen_h > 0 {
        (screen_w, screen_h)
    } else {
        (720, 1280)
    };
    let target = target.clamp(240, 2160);
    let short = sw.min(sh) as f32;
    let scale = (target as f32 / short).min(1.0);
    let even = |v: f32| ((v as i32) / 2 * 2).max(2);
    let w = even(sw as f32 * scale);
    let h = even(sh as f32 * scale);
    let eff_short = w.min(h);
    let bitrate = if eff_short <= 480 {
        2_500_000
    } else if eff_short <= 720 {
        5_000_000
    } else {
        8_000_000
    };
    (w, h, bitrate)
}

/// JNI: dipanggil dari `RustCore.nativeConfig` di Java.
/// Hasil dikemas dalam satu i64: lebar<<36 | tinggi<<23 | bitrate.
#[no_mangle]
pub extern "system" fn Java_com_motiondarkness_recorder_RustCore_nativeConfig(
    _env: *mut c_void,
    _class: *mut c_void,
    screen_w: i32,
    screen_h: i32,
    target: i32,
) -> i64 {
    let (w, h, bitrate) = config(screen_w, screen_h, target);
    ((w as i64) << 36) | ((h as i64) << 23) | (bitrate as i64)
}

#[cfg(test)]
mod tests {
    use super::config;

    #[test]
    fn portrait_720p() {
        assert_eq!(config(1080, 2400, 720), (720, 1600, 5_000_000));
    }

    #[test]
    fn landscape_480p() {
        assert_eq!(config(2400, 1080, 480), (1066, 480, 2_500_000));
    }

    #[test]
    fn never_upscales() {
        // Layar 720p diminta 1080p: tetap 720p, bukan dipaksa naik.
        assert_eq!(config(720, 1600, 1080), (720, 1600, 5_000_000));
    }
}
