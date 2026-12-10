# ✦·₊ 𝑻𝑹𝑷 (MC BOYS MIC Mobile) — Tauri 2 + Rust + WASM + Android

This repository root is the Tauri 2 Mobile project. It runs the **exact 10-stage uncapped destructive DSP engine** (`mcboys-dsp`) on Android in pure Rust:

- **`crates/mcboys-dsp`**: Pure Rust `no_std`-compatible 10-stage DSP engine (`Input Stage`, `3-Stage Overdrive`, `Bitcrusher + SR Reducer`, `Ring Mod + Freq Shifter`, `Bass Destroyer`, `4-Band Maximizer`, `Pitch + Formant Shift`, `Feedback Comb Delay`, `Voice-Gated Noise Layer`, `Punch Clip + Uncapped Post Gain`), Master **Badness (0–100)**, `PARAM_TABLE` single source of truth, and 6 presets matched 1:1 to PC `MCBoysMic`. Compiled both natively (`rlib`) and as `mcboys_dsp.wasm` (`wasm32-unknown-unknown`) with a pre-sized slab allocator and immediate WASM trap panic handler.
- **`crates/mcboys-overlay`**: Rust JNI bridge controlling `McBoysOverlayService` (native Views floating bubble + glass panel), `PermissionActivity`, `DiscordWebViewActivity`, audio route queries, and `TRPLog` diagnostics.
- **`src-tauri`**: Tauri 2 core using `parking_lot::Mutex` (poison-free), `cpal`/Oboe input & safe headphone-only monitoring, `rusqlite`, UDP streamer, and adaptive visibility-aware telemetry.
- **`src/` + `public/worklet/mcboys-worklet.js`**: Vite TypeScript UI (Splash, Onboarding/Profile, Home + Badness slider, Full 10-card FX Rack with Bypass All + JSON Export/Import, 60 fps Visualizer, Presets, Built-in Discord WebView launcher, 3s Mic Test, On-Device Diagnostics HUD).
- **`android-shim/`**: Minimal Android Kotlin layer (`McBoysBridge.kt`, `PermissionActivity.kt`, `McBoysOverlayService.kt`, `OverlayViews.kt`, `DiscordWebViewActivity.kt`, `TRPLog.kt`, and `AndroidManifest.overlay.xml`).

---

## Important Note on No-Root Android Mic Routing

Without root, Android does not allow intercepting another app's microphone capture. The destructive effect only applies inside the **Built-in Discord WebView** (`discord.com/app`) where `getUserMedia` is routed through `mcboys_dsp.wasm` in an `AudioWorklet` (with zero local phone speaker playback).

---

## PC VB-Cable Receiver (UDP Output Route)

When **Output Route** is set to `Wi-Fi / USB Stream -> PC VB-Cable (UDP)`, the phone sends UDP packets to `<PC_IP>:48720`:

- Bytes `0..4`: ASCII `"TRP1"`
- Bytes `4..8`: Little-endian `u32` sample rate (e.g. `48000`)
- Bytes `8..`: Mono little-endian `i16` PCM samples

Quick Python receiver script on your PC (requires `pip install sounddevice numpy`) routed into **CABLE Input (VB-Audio Virtual Cable)**:

```python
import socket, struct, numpy as np, sounddevice as sd

sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
sock.bind(("0.0.0.0", 48720))
stream = sd.OutputStream(samplerate=48000, channels=1, dtype="int16", device="CABLE Input")
stream.start()
while True:
    pkt, _ = sock.recvfrom(8192)
    if len(pkt) > 8 and pkt[:4] == b"TRP1":
        sr = struct.unpack_from("<I", pkt, 4)[0]
        pcm = np.frombuffer(pkt[8:], dtype=np.int16)
        stream.write(pcm)
```

---

## GitHub Actions CI

`.github/workflows/rust.yml` runs on every push to `main`:
1. `test-dsp`: runs `cargo test -p mcboys-dsp` (std + `no_std`), compiles `mcboys_dsp.wasm`, and verifies `mcboys_dsp.wasm` output in Node 20.
2. `build-android-tauri`: initializes Tauri Android, generates launcher/notification/bubble icons, adds `androidx.webkit` & `androidx.core-ktx`, XML-merges `android-shim/AndroidManifest.overlay.xml`, bundles `libc++_shared.so` and `public/worklet/*` into the APK, asserts APK contents, and uploads `MCBoysMic-Mobile-APK` (plus optional signed release APK when `ANDROID_KEYSTORE_BASE64` secret is configured).
