import { invoke } from '@tauri-apps/api/core';
import { listen } from '@tauri-apps/api/event';

export interface RackParams {
  fx_enabled: boolean;
  muted: boolean;
  badness: number;
  input_bypass: boolean;
  pre_gain: number;
  gate_enabled: boolean;
  gate_thresh_db: number;
  overdrive_bypass: boolean;
  hard_drive: number;
  hard_tone: number;
  diode_drive: number;
  diode_tone: number;
  fold_drive: number;
  fold_tone: number;
  bitcrush_bypass: boolean;
  bit_depth: number;
  sample_rate_hz: number;
  bitcrush_mix: number;
  ringmod_bypass: boolean;
  carrier_hz: number;
  ring_mix: number;
  shift_mix: number;
  bass_bypass: boolean;
  sub_mix: number;
  low_shelf_db: number;
  bass_clip_drive: number;
  maximizer_bypass: boolean;
  max_ratio: number;
  max_attack_ms: number;
  max_thresh_db: number;
  max_makeup_db: number;
  pitch_bypass: boolean;
  pitch_semitones: number;
  formant_shift: number;
  comb_bypass: boolean;
  delay_ms: number;
  feedback_pct: number;
  comb_mix: number;
  noise_bypass: boolean;
  noise_level: number;
  pink_balance: number;
  noise_voice_gated: boolean;
  punch_bypass: boolean;
  punch_thresh: number;
  punch_post_gain: number;
}

export interface UserProfile {
  username: string;
  troll_title: string;
  accent_color: string;
  avatar_data_url: string;
  banner_url: string;
  onboarded: boolean;
  total_troll_secs: number;
  loudest_peak: number;
  presets_used: number;
  sessions: number;
  badges: string[];
}

export interface AppSettings {
  selected_mic: string | null;
  output_mode: 'discord' | 'native' | 'udp';
  monitor_enabled: boolean;
  discord_aec_enabled: boolean;
  discord_aec_mode: 'auto' | 'on' | 'off';
  mic_engine: 'auto' | 'wasm' | 'native_feed';
  allow_clean_on_fail: boolean;
  force_phone_mic_with_bt: boolean;
  pip_in_call: boolean;
  force_wasm_fail_debug: boolean;
  udp_send_mode: 'raw' | 'processed';
  tutorial_seen: boolean;
  udp_target: string;
  auto_start: boolean;
  volume_push_to_destroy: boolean;
  overlay_enabled: boolean;
  overlay_x: number;
  overlay_y: number;
  active_preset_idx: number;
}

export interface CustomPreset {
  name: string;
  params: RackParams;
}

export interface PersistedBundle {
  profile: UserProfile;
  settings: AppSettings;
  rack: RackParams;
  custom_presets: CustomPreset[];
}

export interface PermissionStatus {
  mic: boolean;
  notif: boolean;
  overlay: boolean;
  permanently_denied: boolean;
}

export interface MicTestResult {
  sample_rate: number;
  device_name: string;
  in_rms: number;
  in_peak: number;
  out_rms: number;
  out_peak: number;
  played_on_headphones: boolean;
  note: string;
}

export interface UdpStats {
  streaming: boolean;
  target: string;
  send_mode: string;
  packets_sent: number;
  pkt_per_sec: number;
  last_seq: number;
}

export interface FullStatePayload {
  bundle: PersistedBundle;
  mics: string[];
  active_input_route: string;
  is_live: boolean;
  active_path: 'none' | 'native' | 'discord_web_view';
  preset_names: string[];
  has_headset: boolean;
}

export interface TelemetryFrame {
  is_live: boolean;
  in_peak: number;
  out_peak: number;
  is_clipping: boolean;
  bands: number[];
  wave: number[];
  stage_peaks: number[];
}

export interface CheckpointItem {
  id: string;
  title: string;
  state: 'IDLE' | 'OK' | 'FAIL';
  reason: string;
  ts: string;
}

export interface DiagnosticsSnapshot {
  device_model?: string;
  android_version?: string;
  webview_package?: string;
  webview_version?: string;
  user_agent?: string;
  record_audio_granted?: boolean;
  post_notifications_granted?: boolean;
  overlay_granted?: boolean;
  fgs_running?: boolean;
  hook_injected?: boolean;
  active_tier?: string;
  aec_status?: string;
  active_input_device?: string;
  engine_mode?: string;
  gum_count?: number;
  audio_ctx_state?: string;
  wasm_ready?: boolean;
  worklet_ready?: boolean;
  input_rms?: number;
  output_rms?: number;
  output_peak?: number;
  native_buf_fill_ms?: number;
  native_underruns?: number;
  pipeline_latency_ms?: number;
  discord_flatten_hint?: boolean;
  quiet_mic_warn?: boolean;
  checkpoints?: CheckpointItem[];
  last_error?: string;
  logs?: string[];
}

export const isTauri = () => typeof window !== 'undefined' && '__TAURI_INTERNALS__' in window;

export async function getFullState(): Promise<FullStatePayload> {
  if (!isTauri()) {
    return {
      mics: ['PREVIEW · Built-in Mic', 'PREVIEW · Headset'],
      active_input_route: 'PREVIEW · Built-in Mic',
      is_live: false,
      active_path: 'none',
      preset_names: ['Loud', 'Destroyed', 'Demon', 'Robot Scream', 'Bass Nuke', 'Total Annihilation'],
      has_headset: false,
      bundle: {
        profile: {
          username: 'PREVIEW',
          troll_title: '✦·₊ BROWSER PREVIEW',
          accent_color: '#4DB8FF',
          avatar_data_url: '/assets/avatar_default.jpg',
          banner_url: '/assets/banner_default.mp4',
          onboarded: true,
          total_troll_secs: 0,
          loudest_peak: 0,
          presets_used: 0,
          sessions: 0,
          badges: ['PREVIEW MODE'],
        },
        settings: {
          selected_mic: null,
          output_mode: 'discord',
          monitor_enabled: false,
          discord_aec_enabled: true,
          discord_aec_mode: 'auto',
          mic_engine: 'auto',
          allow_clean_on_fail: false,
          force_phone_mic_with_bt: true,
          pip_in_call: true,
          force_wasm_fail_debug: false,
          udp_send_mode: 'raw',
          tutorial_seen: false,
          udp_target: '192.168.1.100:48720',
          auto_start: false,
          volume_push_to_destroy: false,
          overlay_enabled: false,
          overlay_x: 24,
          overlay_y: 260,
          active_preset_idx: 1,
        },
        rack: defaultRack(),
        custom_presets: [],
      },
    };
  }
  return invoke('get_full_state');
}

export const setBadness = (val: number) =>
  isTauri() ? invoke<RackParams>('set_badness', { val }) : Promise.resolve(defaultRack());

export const applyPreset = (id: number) =>
  isTauri() ? invoke<RackParams>('apply_preset', { id }) : Promise.resolve(defaultRack());

export const updateRackParams = (params: RackParams) =>
  isTauri() ? invoke<void>('update_rack_params', { params }) : Promise.resolve();

export const exportRackJson = () =>
  isTauri() ? invoke<string>('export_rack_json') : Promise.resolve(JSON.stringify(defaultRack(), null, 2));

export const importRackJson = (json: string) =>
  isTauri() ? invoke<RackParams>('import_rack_json', { json }) : Promise.reject('Browser PREVIEW mode');

export const saveCustomPreset = (name: string) =>
  isTauri() ? invoke<CustomPreset[]>('save_custom_preset', { name }) : Promise.resolve([]);

export const saveProfile = (profile: UserProfile) =>
  isTauri() ? invoke<void>('save_profile', { profile }) : Promise.resolve();

export const saveSettings = (settings: AppSettings) =>
  isTauri() ? invoke<AppSettings>('save_settings', { settings }) : Promise.resolve(settings);

export const markTutorialSeen = () =>
  isTauri() ? invoke<void>('mark_tutorial_seen') : Promise.resolve();

export const resetTutorialSeen = () =>
  isTauri() ? invoke<AppSettings>('reset_tutorial_seen') : Promise.reject('Browser PREVIEW mode');

export const discoverPcRelay = () =>
  isTauri() ? invoke<string>('discover_pc_relay') : Promise.reject('Discovery requires Android APK');

export const getUdpStats = (): Promise<UdpStats> =>
  isTauri()
    ? invoke<UdpStats>('get_udp_stats')
    : Promise.resolve({ streaming: false, target: '', send_mode: 'raw', packets_sent: 0, pkt_per_sec: 0, last_seq: 0 });

export const exportProfileJson = () =>
  isTauri() ? invoke<string>('export_profile_json') : Promise.resolve('{}');

export const importProfileJson = (json: string) =>
  isTauri() ? invoke<UserProfile>('import_profile_json', { json }) : Promise.reject('Browser PREVIEW mode');

export const startNativeAudio = () =>
  isTauri() ? invoke<void>('start_native_audio') : Promise.resolve();

export const stopNativeAudio = () =>
  isTauri() ? invoke<void>('stop_native_audio') : Promise.resolve();

export const runMicTest = () =>
  isTauri()
    ? invoke<MicTestResult>('run_mic_test')
    : Promise.reject('Mic Test requires native APK runtime');

export const toggleFloatingOverlay = (enabled: boolean) =>
  isTauri() ? invoke<void>('toggle_floating_overlay', { enabled }) : Promise.resolve();

export const openDiscordWebView = (wasmB64: string, workletJs: string, pcmWorkletJs: string) =>
  isTauri() ? invoke<void>('open_discord_webview', { wasmB64, workletJs, pcmWorkletJs }) : Promise.resolve();

export const openSelfTestWebView = (wasmB64: string, workletJs: string, pcmWorkletJs: string) =>
  isTauri() ? invoke<void>('open_selftest_webview', { wasmB64, workletJs, pcmWorkletJs }) : Promise.resolve();

export const requestPermissions = (wantOverlay = false): Promise<PermissionStatus> =>
  isTauri()
    ? invoke<PermissionStatus>('request_permissions', { wantOverlay })
    : Promise.resolve({ mic: true, notif: true, overlay: false, permanently_denied: false });

export const openAppSettings = () =>
  isTauri() ? invoke<void>('open_app_settings') : Promise.resolve();

export const getDiagnostics = async (): Promise<DiagnosticsSnapshot> => {
  if (!isTauri()) return { webview_version: 'PREVIEW', checkpoints: [], logs: ['Browser preview active'] };
  const raw = await invoke<string>('get_diagnostics');
  try { return JSON.parse(raw); } catch { return { last_error: raw }; }
};

export function onEvent<T>(name: string, cb: (payload: T) => void) {
  if (!isTauri()) return () => {};
  let unlisten: (() => void) | undefined;
  listen<T>(name, (ev) => cb(ev.payload)).then((u) => {
    unlisten = u;
  });
  return () => unlisten?.();
}

export const onTelemetry = (cb: (frame: TelemetryFrame) => void) => onEvent<TelemetryFrame>('telemetry', cb);

export async function loadWasmWorkletBase64(): Promise<string> {
  try {
    const resp = await fetch('/worklet/mcboys_dsp.wasm');
    if (!resp.ok) return '';
    const buf = await resp.arrayBuffer();
    const bytes = new Uint8Array(buf);
    let bin = '';
    for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
    return btoa(bin);
  } catch {
    return '';
  }
}

export async function loadWorkletJs(): Promise<string> {
  try {
    const resp = await fetch('/worklet/mcboys-worklet.js');
    if (!resp.ok) return '';
    return await resp.text();
  } catch {
    return '';
  }
}

export async function loadPcmWorkletJs(): Promise<string> {
  try {
    const resp = await fetch('/worklet/pcm-player-worklet.js');
    if (!resp.ok) return '';
    return await resp.text();
  } catch {
    return '';
  }
}

export function defaultRack(): RackParams {
  return {
    fx_enabled: true,
    muted: false,
    badness: 78,
    input_bypass: false,
    pre_gain: 65,
    gate_enabled: false,
    gate_thresh_db: -48,
    overdrive_bypass: false,
    hard_drive: 88,
    hard_tone: 0.72,
    diode_drive: 82,
    diode_tone: 0.7,
    fold_drive: 65,
    fold_tone: 0.8,
    bitcrush_bypass: false,
    bit_depth: 5,
    sample_rate_hz: 7500,
    bitcrush_mix: 0.85,
    ringmod_bypass: true,
    carrier_hz: 240,
    ring_mix: 0.65,
    shift_mix: 0.45,
    bass_bypass: true,
    sub_mix: 0.75,
    low_shelf_db: 18,
    bass_clip_drive: 3.0,
    maximizer_bypass: false,
    max_ratio: 100,
    max_attack_ms: 0,
    max_thresh_db: -34,
    max_makeup_db: 30,
    pitch_bypass: true,
    pitch_semitones: 0,
    formant_shift: 0,
    comb_bypass: true,
    delay_ms: 9,
    feedback_pct: 65,
    comb_mix: 0.5,
    noise_bypass: false,
    noise_level: 0.35,
    pink_balance: 0.25,
    noise_voice_gated: true,
    punch_bypass: false,
    punch_thresh: 0.9,
    punch_post_gain: 4.5,
  };
}
