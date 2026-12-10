mod audio;
mod storage;

use audio::{MicTestResult, NativeAudioEngine, SharedDspState, UdpStats};
use mcboys_dsp::params::{RackParams, PRESET_NAMES};
use parking_lot::Mutex;
use serde::Serialize;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{mpsc, Arc, OnceLock};
use storage::{AppSettings, CustomPreset, PersistedBundle, SqliteStore, UserProfile};
use tauri::{AppHandle, Emitter, Manager, State, WindowEvent};

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum ActivePath {
    None,
    Native,
    DiscordWebView,
}

#[derive(Clone, Debug, Serialize)]
pub struct PermissionStatus {
    pub mic: bool,
    pub notif: bool,
    pub overlay: bool,
    pub permanently_denied: bool,
}

#[derive(Clone, Serialize)]
pub struct FullStatePayload {
    pub bundle: PersistedBundle,
    pub mics: Vec<String>,
    pub active_input_route: String,
    pub is_live: bool,
    pub active_path: ActivePath,
    pub preset_names: Vec<String>,
    pub has_headset: bool,
}

#[cfg_attr(not(target_os = "android"), allow(dead_code))]
#[derive(Clone, Serialize)]
struct OverlayStateEvent {
    running: bool,
}

struct AppContext {
    store: Mutex<SqliteStore>,
    audio: Mutex<NativeAudioEngine>,
    dsp: Arc<Mutex<SharedDspState>>,
    bundle: Mutex<PersistedBundle>,
    active_path: Mutex<ActivePath>,
    #[cfg_attr(not(target_os = "android"), allow(dead_code))]
    pre_push_fx: Mutex<Option<bool>>,
    #[cfg_attr(not(target_os = "android"), allow(dead_code))]
    perm_waiter: Mutex<Option<mpsc::Sender<PermissionStatus>>>,
    window_visible: AtomicBool,
    overlay_running: AtomicBool,
    app: AppHandle,
}

static LIVE_CTX: OnceLock<Arc<AppContext>> = OnceLock::new();

fn compute_effective_aec(mode: &str, has_headset: bool) -> bool {
    match mode {
        "on" => true,
        "off" => false,
        _ => !has_headset, // auto: OFF with headset (no HW NS/AGC flattening), ON on phone speaker
    }
}

fn build_discord_params_payload(rack: &RackParams, settings: &AppSettings) -> String {
    let has_hs = mcboys_overlay::has_headset_output();
    let eff_aec = compute_effective_aec(&settings.discord_aec_mode, has_hs);
    serde_json::json!({
        "params_json": serde_json::to_string(rack).unwrap_or_default(),
        "aec": eff_aec,
        "aec_mode": settings.discord_aec_mode,
        "has_headset": has_hs,
        "vol_ptd": settings.volume_push_to_destroy,
        "mic_engine": settings.mic_engine,
        "allow_clean_on_fail": settings.allow_clean_on_fail,
        "force_wasm_fail": settings.force_wasm_fail_debug,
        "force_bt_bypass": settings.force_phone_mic_with_bt,
        "pip_in_call": settings.pip_in_call,
    })
    .to_string()
}

fn build_overlay_state_payload(bundle: &PersistedBundle) -> String {
    serde_json::json!({
        "rack": bundle.rack,
        "profile": bundle.profile,
        "active_preset": bundle.settings.active_preset_idx,
        "x": bundle.settings.overlay_x,
        "y": bundle.settings.overlay_y,
    })
    .to_string()
}

fn sync_rack_everywhere(
    ctx: &AppContext,
    rack: &RackParams,
    preset_idx: Option<u32>,
    emit_to_ui: bool,
) {
    let (ov_payload, dc_payload) = {
        let mut b = ctx.bundle.lock();
        b.rack = rack.clone();
        if let Some(idx) = preset_idx {
            b.settings.active_preset_idx = idx;
            let _ = ctx.store.lock().save_settings(&b.settings);
        }
        (
            build_overlay_state_payload(&b),
            build_discord_params_payload(&b.rack, &b.settings),
        )
    };
    let _ = ctx.store.lock().save_rack(rack);
    {
        let mut st = ctx.dsp.lock();
        st.rack.params = rack.clone();
    }
    let _ = mcboys_overlay::push_discord_params(&dc_payload);
    if ctx.overlay_running.load(Ordering::Relaxed) {
        let _ = mcboys_overlay::sync_overlay_state(&ov_payload);
    }
    if emit_to_ui {
        let _ = ctx.app.emit("rack-changed", rack.clone());
    }
}

#[cfg(target_os = "android")]
#[no_mangle]
pub extern "C" fn Java_com_mcboys_mic_McBoysBridge_nativeOverlayCommand(
    mut env: jni::JNIEnv,
    _cls: jni::objects::JClass,
    cmd: jni::objects::JString,
    val: f32,
) {
    let Ok(cmd_str) = env.get_string(&cmd) else { return };
    let cmd_str: String = cmd_str.into();
    let Some(ctx) = LIVE_CTX.get() else { return };

    let mut next_preset: Option<u32> = None;
    let next_rack = {
        let b = ctx.bundle.lock();
        let mut r = b.rack.clone();
        match cmd_str.as_str() {
            "badness" => r.apply_badness(val),
            "preset" => {
                let fx = r.fx_enabled;
                let m = r.muted;
                let id = val as u32;
                r = RackParams::preset(id);
                r.fx_enabled = fx;
                r.muted = m;
                next_preset = Some(id);
            }
            "mute" => r.muted = val >= 0.5,
            "fx" => r.fx_enabled = val >= 0.5,
            _ => return,
        }
        r
    };
    if next_preset.is_some() {
        let mut b = ctx.bundle.lock();
        b.profile.presets_used += 1;
        let _ = ctx.store.lock().save_profile(&b.profile);
    }
    sync_rack_everywhere(ctx, &next_rack, next_preset, true);
}

#[cfg(target_os = "android")]
#[no_mangle]
pub extern "C" fn Java_com_mcboys_mic_McBoysBridge_nativeOverlayStateChanged(
    _env: jni::JNIEnv,
    _cls: jni::objects::JClass,
    running: jni::sys::jboolean,
) {
    let is_run = running != 0;
    let Some(ctx) = LIVE_CTX.get() else { return };
    ctx.overlay_running.store(is_run, Ordering::Relaxed);
    {
        let mut b = ctx.bundle.lock();
        b.settings.overlay_enabled = is_run;
        let _ = ctx.store.lock().save_settings(&b.settings);
    }
    let _ = ctx.app.emit("overlay-state", OverlayStateEvent { running: is_run });
}

#[cfg(target_os = "android")]
#[no_mangle]
pub extern "C" fn Java_com_mcboys_mic_McBoysBridge_nativePermissionResult(
    _env: jni::JNIEnv,
    _cls: jni::objects::JClass,
    mic: jni::sys::jboolean,
    notif: jni::sys::jboolean,
    overlay: jni::sys::jboolean,
    permanently_denied: jni::sys::jboolean,
) {
    let status = PermissionStatus {
        mic: mic != 0,
        notif: notif != 0,
        overlay: overlay != 0,
        permanently_denied: permanently_denied != 0,
    };
    if let Some(ctx) = LIVE_CTX.get() {
        if let Some(tx) = ctx.perm_waiter.lock().take() {
            let _ = tx.send(status.clone());
        }
        let _ = ctx.app.emit("permissions", status);
    }
}

#[cfg(target_os = "android")]
#[no_mangle]
pub extern "C" fn Java_com_mcboys_mic_McBoysBridge_nativeHeadsetDisconnected(
    _env: jni::JNIEnv,
    _cls: jni::objects::JClass,
) {
    let Some(ctx) = LIVE_CTX.get() else { return };
    ctx.audio.lock().kill_monitor();
    let (updated, dc_payload) = {
        let mut b = ctx.bundle.lock();
        b.settings.monitor_enabled = false;
        let has_hs = mcboys_overlay::has_headset_output();
        b.settings.discord_aec_enabled = compute_effective_aec(&b.settings.discord_aec_mode, has_hs);
        let _ = ctx.store.lock().save_settings(&b.settings);
        let dc = build_discord_params_payload(&b.rack, &b.settings);
        (b.settings.clone(), dc)
    };
    let _ = mcboys_overlay::push_discord_params(&dc_payload);
    let _ = ctx.app.emit("route-changed", updated);
}

#[cfg(target_os = "android")]
#[no_mangle]
pub extern "C" fn Java_com_mcboys_mic_McBoysBridge_nativeAudioRouteChanged(
    _env: jni::JNIEnv,
    _cls: jni::objects::JClass,
) {
    let Some(ctx) = LIVE_CTX.get() else { return };
    let (updated, dc_payload) = {
        let mut b = ctx.bundle.lock();
        let has_hs = mcboys_overlay::has_headset_output();
        b.settings.discord_aec_enabled = compute_effective_aec(&b.settings.discord_aec_mode, has_hs);
        let _ = ctx.store.lock().save_settings(&b.settings);
        let dc = build_discord_params_payload(&b.rack, &b.settings);
        (b.settings.clone(), dc)
    };
    let _ = mcboys_overlay::push_discord_params(&dc_payload);
    let _ = ctx.app.emit("route-changed", updated);
}

#[cfg(target_os = "android")]
#[no_mangle]
pub extern "C" fn Java_com_mcboys_mic_McBoysBridge_nativeDiscordAudioEvent(
    mut env: jni::JNIEnv,
    _cls: jni::objects::JClass,
    _in_rms: f32,
    out_rms: f32,
    ready: jni::sys::jboolean,
    last_err: jni::objects::JString,
) {
    let err: String = env.get_string(&last_err).map(Into::into).unwrap_or_default();
    let Some(ctx) = LIVE_CTX.get() else { return };
    if out_rms > 0.0 {
        let mut b = ctx.bundle.lock();
        if out_rms > b.profile.loudest_peak {
            b.profile.loudest_peak = out_rms;
            let _ = ctx.store.lock().save_profile(&b.profile);
        }
    }
    let _ = ctx.app.emit(
        "discord-status",
        serde_json::json!({ "ready": ready != 0, "err": err, "out_rms": out_rms }),
    );
}

#[cfg(target_os = "android")]
#[no_mangle]
pub extern "C" fn Java_com_mcboys_mic_McBoysBridge_nativeDiscordClosed(
    _env: jni::JNIEnv,
    _cls: jni::objects::JClass,
) {
    let Some(ctx) = LIVE_CTX.get() else { return };
    ctx.audio.lock().stop();
    let _ = mcboys_overlay::set_bt_mic_bypass(false);
    let mut path = ctx.active_path.lock();
    if *path == ActivePath::DiscordWebView {
        *path = ActivePath::None;
        let _ = ctx.app.emit("path-changed", ActivePath::None);
    }
}

#[cfg(target_os = "android")]
#[no_mangle]
pub extern "C" fn Java_com_mcboys_mic_McBoysBridge_nativePushToDestroy(
    _env: jni::JNIEnv,
    _cls: jni::objects::JClass,
    active: jni::sys::jboolean,
) {
    let Some(ctx) = LIVE_CTX.get() else { return };
    let pressed = active != 0;
    let next_rack = {
        let mut prev_slot = ctx.pre_push_fx.lock();
        let b = ctx.bundle.lock();
        let mut r = b.rack.clone();
        if pressed {
            if prev_slot.is_none() {
                *prev_slot = Some(r.fx_enabled);
            }
            r.fx_enabled = true;
        } else if let Some(prev) = prev_slot.take() {
            r.fx_enabled = prev;
        }
        r
    };
    sync_rack_everywhere(ctx, &next_rack, None, true);
}

#[cfg(target_os = "android")]
#[no_mangle]
pub extern "C" fn Java_com_mcboys_mic_McBoysBridge_nativeStartFeed(
    _env: jni::JNIEnv,
    _cls: jni::objects::JClass,
) -> jni::sys::jboolean {
    let Some(ctx) = LIVE_CTX.get() else {
        return 0;
    };
    let mic = ctx.bundle.lock().settings.selected_mic.clone();
    let mut a = ctx.audio.lock();
    a.configure_udp(false, "", "raw");
    let ok = a.start(mic.as_deref(), false, true).is_ok();
    u8::from(ok)
}

#[cfg(target_os = "android")]
#[no_mangle]
pub extern "C" fn Java_com_mcboys_mic_McBoysBridge_nativeStopFeed(
    _env: jni::JNIEnv,
    _cls: jni::objects::JClass,
) {
    let Some(ctx) = LIVE_CTX.get() else { return };
    ctx.audio.lock().stop();
}

#[cfg(target_os = "android")]
#[no_mangle]
pub extern "C" fn Java_com_mcboys_mic_McBoysBridge_nativePullPcmB64(
    env: jni::JNIEnv,
    _cls: jni::objects::JClass,
    max_samples: jni::sys::jint,
) -> jni::sys::jstring {
    let b64 = if let Some(ctx) = LIVE_CTX.get() {
        ctx.audio.lock().pull_pcm_b64(max_samples.max(1) as usize)
    } else {
        String::new()
    };
    env.new_string(b64)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[tauri::command]
fn get_full_state(ctx: State<Arc<AppContext>>) -> FullStatePayload {
    let mut bundle = ctx.bundle.lock().clone();
    let has_headset = mcboys_overlay::has_headset_output();
    bundle.settings.discord_aec_enabled =
        compute_effective_aec(&bundle.settings.discord_aec_mode, has_headset);
    let is_live = ctx.audio.lock().is_live;
    let active_path = *ctx.active_path.lock();
    let mics = NativeAudioEngine::list_inputs();
    let active_input_route = mcboys_overlay::get_active_input_route();
    let _ = mcboys_overlay::register_noisy_receiver();
    FullStatePayload {
        bundle,
        mics,
        active_input_route,
        is_live,
        active_path,
        preset_names: PRESET_NAMES.iter().map(|s| s.to_string()).collect(),
        has_headset,
    }
}

#[tauri::command]
fn set_badness(ctx: State<Arc<AppContext>>, val: f32) -> Result<RackParams, String> {
    let mut updated = ctx.bundle.lock().rack.clone();
    updated.apply_badness(val);
    sync_rack_everywhere(ctx.inner(), &updated, None, false);
    Ok(updated)
}

#[tauri::command]
fn apply_preset(ctx: State<Arc<AppContext>>, id: u32) -> Result<RackParams, String> {
    let updated = {
        let mut b = ctx.bundle.lock();
        let mut next = RackParams::preset(id);
        next.fx_enabled = b.rack.fx_enabled;
        next.muted = b.rack.muted;
        b.profile.presets_used += 1;
        let _ = ctx.store.lock().save_profile(&b.profile);
        next
    };
    sync_rack_everywhere(ctx.inner(), &updated, Some(id), false);
    Ok(updated)
}

#[tauri::command]
fn update_rack_params(ctx: State<Arc<AppContext>>, params: RackParams) -> Result<(), String> {
    sync_rack_everywhere(ctx.inner(), &params, None, false);
    Ok(())
}

#[tauri::command]
fn export_rack_json(ctx: State<Arc<AppContext>>) -> Result<String, String> {
    let b = ctx.bundle.lock();
    serde_json::to_string_pretty(&b.rack).map_err(|e| e.to_string())
}

#[tauri::command]
fn import_rack_json(ctx: State<Arc<AppContext>>, json: String) -> Result<RackParams, String> {
    let r: RackParams = serde_json::from_str(&json).map_err(|e| e.to_string())?;
    sync_rack_everywhere(ctx.inner(), &r, None, true);
    Ok(r)
}

#[tauri::command]
fn save_custom_preset(
    ctx: State<Arc<AppContext>>,
    name: String,
) -> Result<Vec<CustomPreset>, String> {
    let mut b = ctx.bundle.lock();
    let rack = b.rack.clone();
    ctx.store.lock().upsert_custom_preset(&name, &rack)?;
    if let Some(existing) = b.custom_presets.iter_mut().find(|p| p.name == name) {
        existing.params = rack;
    } else {
        b.custom_presets.push(CustomPreset { name, params: rack });
    }
    Ok(b.custom_presets.clone())
}

#[tauri::command]
fn save_profile(ctx: State<Arc<AppContext>>, profile: UserProfile) -> Result<(), String> {
    let ov_payload = {
        let mut b = ctx.bundle.lock();
        b.profile = profile.clone();
        ctx.store.lock().save_profile(&profile)?;
        build_overlay_state_payload(&b)
    };
    if ctx.overlay_running.load(Ordering::Relaxed) {
        let _ = mcboys_overlay::sync_overlay_state(&ov_payload);
    }
    Ok(())
}

#[tauri::command]
fn save_settings(
    ctx: State<Arc<AppContext>>,
    mut settings: AppSettings,
) -> Result<AppSettings, String> {
    let has_hs = mcboys_overlay::has_headset_output();
    if settings.monitor_enabled && !has_hs {
        settings.monitor_enabled = false;
    }
    settings.discord_aec_enabled = compute_effective_aec(&settings.discord_aec_mode, has_hs);
    let dc_payload = {
        let mut b = ctx.bundle.lock();
        b.settings = settings.clone();
        build_discord_params_payload(&b.rack, &b.settings)
    };
    {
        let mut a = ctx.audio.lock();
        a.configure_udp(
            settings.output_mode == "udp",
            &settings.udp_target,
            &settings.udp_send_mode,
        );
        if settings.output_mode == "discord" {
            a.stop();
            let mut p = ctx.active_path.lock();
            if *p == ActivePath::Native {
                *p = ActivePath::None;
            }
        } else if !settings.monitor_enabled {
            a.kill_monitor();
        }
    }
    let _ = mcboys_overlay::set_bt_mic_bypass(settings.force_phone_mic_with_bt);
    ctx.store.lock().save_settings(&settings)?;
    let _ = mcboys_overlay::push_discord_params(&dc_payload);
    Ok(settings)
}

#[tauri::command]
fn mark_tutorial_seen(ctx: State<Arc<AppContext>>) -> Result<(), String> {
    let mut b = ctx.bundle.lock();
    if !b.settings.tutorial_seen {
        b.settings.tutorial_seen = true;
        ctx.store.lock().save_settings(&b.settings)?;
    }
    Ok(())
}

#[tauri::command]
fn reset_tutorial_seen(ctx: State<Arc<AppContext>>) -> Result<AppSettings, String> {
    let mut b = ctx.bundle.lock();
    b.settings.tutorial_seen = false;
    ctx.store.lock().save_settings(&b.settings)?;
    Ok(b.settings.clone())
}

#[tauri::command]
async fn discover_pc_relay() -> Result<String, String> {
    tauri::async_runtime::spawn_blocking(audio::discover_pc_relay)
        .await
        .map_err(|e| e.to_string())?
}

#[tauri::command]
fn get_udp_stats(ctx: State<Arc<AppContext>>) -> UdpStats {
    let live = ctx.audio.lock().is_live;
    let stats = ctx.dsp.lock().udp_stats(live);
    stats
}

#[tauri::command]
fn export_profile_json(ctx: State<Arc<AppContext>>) -> Result<String, String> {
    let b = ctx.bundle.lock();
    serde_json::to_string_pretty(&b.profile).map_err(|e| e.to_string())
}

#[tauri::command]
fn import_profile_json(ctx: State<Arc<AppContext>>, json: String) -> Result<UserProfile, String> {
    let p: UserProfile = serde_json::from_str(&json).map_err(|e| e.to_string())?;
    let mut b = ctx.bundle.lock();
    b.profile = p.clone();
    ctx.store.lock().save_profile(&p)?;
    Ok(p)
}

#[tauri::command]
fn start_native_audio(ctx: State<Arc<AppContext>>) -> Result<(), String> {
    let active = *ctx.active_path.lock();
    if active == ActivePath::DiscordWebView {
        return Err(
            "Built-in Discord owns the microphone right now. Close Discord first.".to_string(),
        );
    }

    let (mic, mode, monitor, target, send_mode) = {
        let b = ctx.bundle.lock();
        (
            b.settings.selected_mic.clone(),
            b.settings.output_mode.clone(),
            b.settings.monitor_enabled,
            b.settings.udp_target.clone(),
            b.settings.udp_send_mode.clone(),
        )
    };

    if mode == "discord" {
        return Err("Output Route is 'Built-in Discord'. Open the Discord tab to speak, or switch Output Route to Native / UDP in Settings.".to_string());
    }
    if mode == "native" && monitor && !mcboys_overlay::has_headset_output() {
        return Err("Plug in wired or Bluetooth headphones to monitor audio safely. Phone speaker monitoring is blocked to prevent feedback.".to_string());
    }

    let use_monitor = mode == "native" && monitor;
    {
        let mut a = ctx.audio.lock();
        a.configure_udp(mode == "udp", &target, &send_mode);
        a.start(mic.as_deref(), use_monitor, false)?;
    }
    {
        let mut b = ctx.bundle.lock();
        b.profile.sessions += 1;
        let _ = ctx.store.lock().save_profile(&b.profile);
    }
    *ctx.active_path.lock() = ActivePath::Native;
    let _ = ctx.app.emit("path-changed", ActivePath::Native);
    Ok(())
}

#[tauri::command]
fn stop_native_audio(ctx: State<Arc<AppContext>>) {
    ctx.audio.lock().stop();
    let mut path = ctx.active_path.lock();
    if *path == ActivePath::Native {
        *path = ActivePath::None;
        let _ = ctx.app.emit("path-changed", ActivePath::None);
    }
}

#[tauri::command]
async fn run_mic_test(ctx: State<'_, Arc<AppContext>>) -> Result<MicTestResult, String> {
    let active = *ctx.active_path.lock();
    if active == ActivePath::DiscordWebView {
        return Err("Close Discord call first before running Mic Test.".to_string());
    }
    let (mic, rack) = {
        let b = ctx.bundle.lock();
        (b.settings.selected_mic.clone(), b.rack.clone())
    };
    let shared = Arc::clone(ctx.inner());
    let allow_playback = mcboys_overlay::has_headset_output();
    tauri::async_runtime::spawn_blocking(move || {
        shared
            .audio
            .lock()
            .run_mic_test(mic.as_deref(), rack, allow_playback)
    })
    .await
    .map_err(|e| e.to_string())?
}

#[tauri::command]
fn toggle_floating_overlay(ctx: State<Arc<AppContext>>, enabled: bool) -> Result<(), String> {
    let state_json = {
        let b = ctx.bundle.lock();
        build_overlay_state_payload(&b)
    };
    mcboys_overlay::set_overlay_enabled(enabled, &state_json)
}

fn prepare_webview_payload(
    ctx: &AppContext,
    wasm_b64: String,
    worklet_js: String,
    pcm_worklet_js: String,
    mode: &str,
) -> Result<String, String> {
    if wasm_b64.is_empty() && worklet_js.is_empty() {
        return Err("WASM / worklet missing from bundle".to_string());
    }
    ctx.audio.lock().stop();
    *ctx.active_path.lock() = ActivePath::DiscordWebView;
    let _ = ctx.app.emit("path-changed", ActivePath::DiscordWebView);

    let b = ctx.bundle.lock();
    let _ = mcboys_overlay::set_bt_mic_bypass(b.settings.force_phone_mic_with_bt);
    let has_hs = mcboys_overlay::has_headset_output();
    let eff_aec = compute_effective_aec(&b.settings.discord_aec_mode, has_hs);
    Ok(serde_json::json!({
        "mode": mode,
        "wasm_b64": wasm_b64,
        "worklet_js": worklet_js,
        "pcm_worklet_js": pcm_worklet_js,
        "params_json": serde_json::to_string(&b.rack).unwrap_or_default(),
        "aec": eff_aec,
        "aec_mode": b.settings.discord_aec_mode,
        "has_headset": has_hs,
        "mic": b.settings.selected_mic.clone().unwrap_or_default(),
        "vol_ptd": b.settings.volume_push_to_destroy,
        "mic_engine": b.settings.mic_engine,
        "allow_clean_on_fail": b.settings.allow_clean_on_fail,
        "force_wasm_fail": b.settings.force_wasm_fail_debug,
        "force_bt_bypass": b.settings.force_phone_mic_with_bt,
        "pip_in_call": b.settings.pip_in_call,
        "preset_names": PRESET_NAMES,
    })
    .to_string())
}

#[tauri::command]
fn open_discord_webview(
    ctx: State<Arc<AppContext>>,
    wasm_b64: String,
    worklet_js: String,
    pcm_worklet_js: String,
) -> Result<(), String> {
    let payload = prepare_webview_payload(ctx.inner(), wasm_b64, worklet_js, pcm_worklet_js, "discord")?;
    mcboys_overlay::open_discord_webview(&payload)
}

#[tauri::command]
fn open_selftest_webview(
    ctx: State<Arc<AppContext>>,
    wasm_b64: String,
    worklet_js: String,
    pcm_worklet_js: String,
) -> Result<(), String> {
    let payload = prepare_webview_payload(ctx.inner(), wasm_b64, worklet_js, pcm_worklet_js, "selftest")?;
    mcboys_overlay::open_selftest_webview(&payload)
}

#[tauri::command]
async fn request_permissions(
    ctx: State<'_, Arc<AppContext>>,
    want_overlay: bool,
) -> Result<PermissionStatus, String> {
    #[cfg(not(target_os = "android"))]
    {
        let _ = (ctx, want_overlay);
        Ok(PermissionStatus {
            mic: true,
            notif: true,
            overlay: false,
            permanently_denied: false,
        })
    }
    #[cfg(target_os = "android")]
    {
        let (tx, rx) = mpsc::channel::<PermissionStatus>();
        *ctx.perm_waiter.lock() = Some(tx);
        mcboys_overlay::request_android_permissions(want_overlay)?;
        let res = tauri::async_runtime::spawn_blocking(move || {
            rx.recv_timeout(std::time::Duration::from_secs(60))
                .map_err(|_| "Permission prompt timed out".to_string())
        })
        .await
        .map_err(|e| e.to_string())??;
        Ok(res)
    }
}

#[tauri::command]
fn open_app_settings() -> Result<(), String> {
    mcboys_overlay::open_app_settings()
}

#[tauri::command]
fn get_diagnostics() -> String {
    mcboys_overlay::get_diagnostics_json()
}

fn spawn_telemetry_loop(ctx: Arc<AppContext>) {
    std::thread::spawn(move || loop {
        let visible = ctx.window_visible.load(Ordering::Relaxed);
        let ov_run = ctx.overlay_running.load(Ordering::Relaxed);
        let (live, snap) = if let Some(a) = ctx.audio.try_lock() {
            let l = a.is_live;
            let s = if l && (visible || ov_run) {
                a.shared.try_lock().map(|st| st.snapshot(true))
            } else {
                None
            };
            (l, s)
        } else {
            (false, None)
        };

        if let Some(ref f) = snap {
            if ov_run {
                let _ = mcboys_overlay::update_overlay_telemetry(f.in_peak, f.out_peak, true);
            }
            if f.out_peak > 0.05 {
                if let Some(mut b) = ctx.bundle.try_lock() {
                    if f.out_peak > b.profile.loudest_peak {
                        b.profile.loudest_peak = f.out_peak;
                        if let Some(st) = ctx.store.try_lock() {
                            let _ = st.save_profile(&b.profile);
                        }
                    }
                }
            }
            if visible {
                let _ = ctx.app.emit("telemetry", f.clone());
            }
        } else if !live && ov_run {
            let _ = mcboys_overlay::update_overlay_telemetry(0.0, 0.0, false);
        }

        let sleep_ms = if live && visible {
            16
        } else if live || ov_run {
            50
        } else {
            250
        };
        std::thread::sleep(std::time::Duration::from_millis(sleep_ms));
    });
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .setup(|app| {
            let data_dir = app
                .path()
                .app_data_dir()
                .or_else(|_| app.path().app_local_data_dir())
                .or_else(|_| app.path().app_cache_dir())
                .unwrap_or_else(|_| std::env::temp_dir());
            let store = SqliteStore::open(&data_dir.join("mcboys_mic.db"))
                .unwrap_or_else(|_| SqliteStore::open_in_memory_fallback());
            let mut bundle = store.load_bundle();
            bundle.settings.monitor_enabled = false;
            bundle.settings.overlay_enabled = false;
            let audio = NativeAudioEngine::new(bundle.rack.clone());
            let dsp = Arc::clone(&audio.shared);

            let ctx = Arc::new(AppContext {
                store: Mutex::new(store),
                audio: Mutex::new(audio),
                dsp,
                bundle: Mutex::new(bundle),
                active_path: Mutex::new(ActivePath::None),
                pre_push_fx: Mutex::new(None),
                perm_waiter: Mutex::new(None),
                window_visible: AtomicBool::new(true),
                overlay_running: AtomicBool::new(false),
                app: app.handle().clone(),
            });
            let _ = LIVE_CTX.set(Arc::clone(&ctx));
            spawn_telemetry_loop(Arc::clone(&ctx));
            app.manage(ctx);
            Ok(())
        })
        .on_window_event(|window, event| {
            if let WindowEvent::Focused(focused) = event {
                if let Some(ctx) = window.try_state::<Arc<AppContext>>() {
                    ctx.window_visible.store(*focused, Ordering::Relaxed);
                }
            }
        })
        .invoke_handler(tauri::generate_handler![
            get_full_state,
            set_badness,
            apply_preset,
            update_rack_params,
            export_rack_json,
            import_rack_json,
            save_custom_preset,
            save_profile,
            save_settings,
            mark_tutorial_seen,
            reset_tutorial_seen,
            discover_pc_relay,
            get_udp_stats,
            open_selftest_webview,
            export_profile_json,
            import_profile_json,
            start_native_audio,
            stop_native_audio,
            run_mic_test,
            toggle_floating_overlay,
            open_discord_webview,
            request_permissions,
            open_app_settings,
            get_diagnostics
        ])
        .run(tauri::generate_context!())
        .expect("error while running tauri application");
}
