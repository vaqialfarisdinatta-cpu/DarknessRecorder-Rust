# Darkness Recorder

Perekam layar Android yang ringan, dengan inti **Rust**.

- Resolusi pilihan: **480p / 720p / 1080p** @30 fps (tidak upscale melebihi layar asli)
- **Suara game (internal)** terekam masuk ke video, bisa digabung suara mikrofon
- **Ikon melayang** saat merekam: bisa digeser, ketuk untuk berhenti
- Orientasi video lanskap (game) atau potret
- Hasil tersimpan di `Movies/DarknessRecorder`
- Tombol berhenti juga ada di notifikasi

## Kenapa ringan

- Tanpa dependency: tidak ada AndroidX, Compose, atau library pihak ketiga.
- Frame tidak disalin di CPU. Jalurnya:
  `MediaProjection → VirtualDisplay → permukaan encoder MediaCodec`
  (encoder H.264 hardware bawaan HP).
- Inti Rust (`rust-core/`) menghitung ukuran video + bitrate yang aman untuk
  HP low-end, tanpa dependency sama sekali, dan dikompilasi dengan profil
  ukuran terkecil (`opt-level = "z"`, LTO, strip).
- Bitrate: 480p ≈ 2,5 Mbps · 720p ≈ 5 Mbps · 1080p ≈ 8 Mbps.

Catatan jujur: perekaman layar di Android hanya bisa lewat MediaProjection,
jadi shell Android-nya Java tipis dan logika konfigurasinya di Rust. Suara
internal memakai AudioPlaybackCapture resmi Android: suara game terekam bila
game-nya mengizinkan (sebagian kecil game memblokirnya, dan itu tidak bisa
diakali tanpa root). Ikon melayang butuh izin "tampil di atas aplikasi lain".

## Download APK

APK dibangun otomatis oleh GitHub Actions setiap push ke `main`, lalu
dipublikasikan di Release **apk-latest** repo ini sebagai
`DarknessRecorder.apk`. Tinggal download dan install (izinkan install dari
sumber ini kalau diminta Android).

## Build sendiri

Butuh JDK 17, Android SDK 34, Rust + `cargo-ndk`, dan Gradle 8.9:

```bash
cargo ndk -t arm64-v8a -t armeabi-v7a -o app/src/main/jniLibs \
  build --release --manifest-path rust-core/Cargo.toml
gradle assembleDebug
```

APK ada di `app/build/outputs/apk/debug/app-debug.apk`.
Minimum Android 10 (API 29).
