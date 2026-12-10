# ✦·₊ 𝑻𝑹𝑷 (MC BOYS MIC Mobile) — Tauri 2 + Rust + WASM + Android

This repository root is the Tauri 2 Mobile project. It runs the **exact 10-stage uncapped destructive DSP engine** (`mcboys-dsp`) on Android in pure Rust:

- **`crates/mcboys-dsp`**: Pure Rust `no_std`-compatible 10-stage DSP engine (`Input Stage`, `3-Stage Overdrive`, `Bitcrusher + SR Reducer`, `Ring Mod + Freq Shifter`, `Bass Destroyer`, `4-Band Maximizer`, `Pitch + Formant Shift`, `Feedback Comb Delay`, `Voice-Gated Noise Layer`, `Punch Clip + Uncapped Post Gain`), Master **Badness (0–100)**, `PARAM_TABLE` single source of truth, `dsp_reset`, and 6 presets matched 1:1 to PC `MCBoysMic`.
- **`crates/mcboys-overlay`**: Rust JNI bridge controlling `McBoysOverlayService` (native Views floating bubble + glass panel + Return-to-call FGS notification), `PermissionActivity`, `DiscordWebViewActivity`, Bluetooth SCO bypass, Wi-Fi low-latency lock, audio route queries, and `TRPLog` `CP1..CP16` diagnostics.
- **`src-tauri`**: Tauri 2 core using `parking_lot::Mutex`, `oboe` low-latency `Unprocessed` Android input (desktop `cpal` fallback), lock-free Path B `HeapRb<i16>` native PCM feed, UDP v2 streamer + LAN discovery, `rusqlite`, and adaptive visibility-aware telemetry.
- **`src/` + `public/worklet/`**: Vite TypeScript UI (Splash, First-run Tutorial + CSS 8-slide fallback, Onboarding/Profile, Home + Badness slider, Full 10-card FX Rack, 60 fps Visualizer, Presets, Built-in Discord WebView + Self-Test launcher, 3s Mic Test, On-Device `CP1..CP16` Diagnostics HUD).
- **`android-shim/`**: Minimal Android Kotlin layer (`McBoysBridge.kt`, `PermissionActivity.kt`, `McBoysOverlayService.kt`, `OverlayViews.kt`, `DiscordWebViewActivity.kt`, `TRPLog.kt`, and `AndroidManifest.overlay.xml`).

---

## No-Root Mic Delivery Paths

Without root, Android does not allow intercepting another app's microphone capture. The destructive effect applies only in:
1. **Path A / Path B (Built-in Discord WebView)**: `discord.com/app` in-app browser with v5 `getUserMedia` hook (Tiers 1–4 WASM AudioWorklet/ScriptProcessor or Tier 5 Path B native Oboe feed). Never plays your own voice on the phone speaker.
2. **Path C (PC Relay over UDP v2)**: Streams phone mic over Wi-Fi / hotspot / USB tether to the Windows `MCBoysMic` WPF app (**Phone (UDP)** input source -> DSP -> VB-Cable Output).

---

## First-Run Tutorial Video Encoding

Drop a vertical screen-recording at `public/assets/tutorial.mp4` (if absent, the app automatically falls back to the animated 8-slide deck synced to `public/assets/tutorial_cues.json`):

```bash
ffmpeg -i in.mp4 -vf scale=720:-2 -c:v libx264 -profile:v main -crf 26 -preset slow -movflags +faststart -c:a aac -b:a 96k tutorial.mp4
```

Target size under 8 MB (H.264 Main, 720x1280, 30 fps, AAC 96 kbps, `faststart`).

---

## PC VB-Cable Receiver (UDP v2 Protocol)

When **Output Route** is set to `Wi-Fi / USB Stream -> PC VB-Cable (UDP)`, the phone sends `480`-sample mono `16-bit` PCM packets (`10 ms @ 48 kHz`) to `<PC_IP>:48720` with a 20-byte little-endian header:

- Bytes `0..4`: `magic` `u32` = `0x31505254` (`"TRP1"`)
- Bytes `4..8`: `seq` `u32` (monotonic packet counter)
- Bytes `8..12`: `timestamp_ms` `u32`
- Bytes `12..16`: `sample_rate` `u32` (`48000`)
- Byte `16`: `channels` `u8` (`1`)
- Byte `17`: `format` `u8` (`1` = `i16` LE)
- Byte `18`: `flags` `u8` (`bit0 = muted`, `bit1 = RAW`, `bit2 = processed`)
- Byte `19`: `reserved` `u8` (`0`)
- Bytes `20..980`: `480` little-endian `i16` samples (`960` bytes)

LAN/USB-tether discovery runs on UDP port `48721`: phone broadcasts `TRPDISCOVER`, PC responds `TRPHERE <ip>:48720`. The attached Windows WPF `MCBoysMic` app implements `UdpMicSource` natively (`Phone (UDP)` in Input Device selector).

---

## GitHub Actions CI

`.github/workflows/rust.yml` runs on every push to `main`:
1. `test-dsp`: runs `cargo test -p mcboys-dsp` (std + `no_std`), compiles `mcboys_dsp.wasm`, and verifies `mcboys_dsp.wasm` output + `-20 dBFS` pink noise RMS equivalence in Node 20.
2. `build-android-tauri`: initializes Tauri Android, generates launcher/notification/bubble icons, adds `androidx.webkit` & `androidx.core-ktx`, XML-merges `android-shim/AndroidManifest.overlay.xml`, bundles `libc++_shared.so` and `public/worklet/*` (`mcboys-worklet.js`, `pcm-player-worklet.js`, `mcboys_dsp.wasm`), asserts APK contents, and uploads `MCBoysMic-Mobile-APK`.
