#[cfg(not(target_os = "android"))]
use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
#[cfg(not(target_os = "android"))]
use cpal::{SampleFormat, Stream, StreamConfig};
use mcboys_dsp::params::RackParams;
use mcboys_dsp::McBoysRack;
#[cfg(target_os = "android")]
use oboe::{
    AudioInputCallback, AudioInputStreamSafe, AudioOutputCallback, AudioOutputStreamSafe,
    AudioStream, AudioStreamAsync, AudioStreamBase, AudioStreamBuilder, AudioStreamSafe,
    ContentType, DataCallbackResult, Input, InputPreset, Mono, Output, PerformanceMode,
    SharingMode, Usage,
};
use parking_lot::Mutex;
use ringbuf::traits::{Consumer, Observer, Producer, Split};
use ringbuf::{CachingCons, CachingProd, HeapRb};
use serde::Serialize;
use std::net::UdpSocket;
#[cfg(target_os = "android")]
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{self, Sender};
use std::sync::Arc;
use std::time::{Duration, Instant};

const TRP_UDP_MAGIC: u32 = 0x3150_5254; // "TRP1" little-endian
const TRP_UDP_SAMPLES_PER_PKT: usize = 480; // 10ms @ 48kHz

#[derive(Clone, Debug, Serialize)]
pub struct TelemetryFrame {
    pub is_live: bool,
    pub in_peak: f32,
    pub out_peak: f32,
    pub is_clipping: bool,
    pub bands: Vec<f32>,
    pub wave: Vec<f32>,
    pub stage_peaks: Vec<f32>,
}

#[derive(Clone, Debug, Serialize)]
pub struct UdpStats {
    pub streaming: bool,
    pub target: String,
    pub send_mode: String,
    pub packets_sent: u64,
    pub pkt_per_sec: u32,
    pub last_seq: u32,
}

#[derive(Clone, Debug, Serialize)]
pub struct MicTestResult {
    pub sample_rate: u32,
    pub device_name: String,
    pub in_rms: f32,
    pub in_peak: f32,
    pub out_rms: f32,
    pub out_peak: f32,
    pub played_on_headphones: bool,
    pub note: String,
}

pub struct SharedDspState {
    pub rack: Box<McBoysRack>,
    pub vis_ring: [f32; 256],
    pub vis_idx: usize,
    pub udp_socket: Option<UdpSocket>,
    pub udp_target: String,
    pub udp_enabled: bool,
    pub udp_send_raw: bool,
    pub udp_seq: u32,
    pub udp_start: Instant,
    pub udp_stage: [i16; TRP_UDP_SAMPLES_PER_PKT],
    pub udp_stage_len: usize,
    pub udp_resample_phase: f64,
    pub udp_resample_last: f32,
    pub udp_buf: Vec<u8>,
    pub udp_packets_total: u64,
    pub udp_pkt_window_start: Instant,
    pub udp_pkt_in_window: u32,
    pub udp_pkt_per_sec: u32,
    pub native_feed_enabled: bool,
    pub pcm_prod: Option<CachingProd<Arc<HeapRb<i16>>>>,
    pub sample_rate: u32,
}

impl SharedDspState {
    pub fn new(initial: RackParams) -> Self {
        let mut rack = McBoysRack::new_boxed(48000.0);
        rack.params = initial;
        let now = Instant::now();
        Self {
            rack,
            vis_ring: [0.0; 256],
            vis_idx: 0,
            udp_socket: None,
            udp_target: String::new(),
            udp_enabled: false,
            udp_send_raw: true,
            udp_seq: 0,
            udp_start: now,
            udp_stage: [0; TRP_UDP_SAMPLES_PER_PKT],
            udp_stage_len: 0,
            udp_resample_phase: 0.0,
            udp_resample_last: 0.0,
            udp_buf: Vec::with_capacity(20 + TRP_UDP_SAMPLES_PER_PKT * 2),
            udp_packets_total: 0,
            udp_pkt_window_start: now,
            udp_pkt_in_window: 0,
            udp_pkt_per_sec: 0,
            native_feed_enabled: false,
            pcm_prod: None,
            sample_rate: 48000,
        }
    }

    pub fn push_audio_frame(
        &mut self,
        raw: &[f32],
        processed: &[f32],
        mut monitor_prod: Option<&mut CachingProd<Arc<HeapRb<f32>>>>,
    ) {
        for &s in processed {
            self.vis_ring[self.vis_idx] = s;
            self.vis_idx = (self.vis_idx + 1) & 255;
            if let Some(ref mut mp) = monitor_prod {
                let _ = mp.try_push(s);
            }
        }

        if self.native_feed_enabled {
            if let Some(ref mut prod) = self.pcm_prod {
                for &s in processed {
                    let i = (s.clamp(-1.0, 1.0) * 32767.0) as i16;
                    if prod.try_push(i).is_err() {
                        break;
                    }
                }
            }
        }

        if self.udp_enabled && !self.udp_target.is_empty() && self.udp_socket.is_some() {
            let src = if self.udp_send_raw { raw } else { processed };
            let flags: u8 = if self.rack.params.muted { 0x01 } else { 0x00 }
                | if self.udp_send_raw { 0x02 } else { 0x04 };
            let in_sr = self.sample_rate.max(8000);
            if in_sr == 48000 {
                for &s in src {
                    let pcm = if self.rack.params.muted {
                        0i16
                    } else {
                        (s.clamp(-1.0, 1.0) * 32767.0) as i16
                    };
                    self.udp_stage[self.udp_stage_len] = pcm;
                    self.udp_stage_len += 1;
                    if self.udp_stage_len >= TRP_UDP_SAMPLES_PER_PKT {
                        self.flush_udp_packet(flags);
                    }
                }
            } else {
                // Zero-alloc linear resample to 48000 Hz mono for UDP receiver compatibility
                let step = in_sr as f64 / 48000.0;
                for &s in src {
                    let prev = self.udp_resample_last;
                    while self.udp_resample_phase < 1.0 {
                        let interp = prev + (s - prev) * self.udp_resample_phase as f32;
                        let pcm = if self.rack.params.muted {
                            0i16
                        } else {
                            (interp.clamp(-1.0, 1.0) * 32767.0) as i16
                        };
                        self.udp_stage[self.udp_stage_len] = pcm;
                        self.udp_stage_len += 1;
                        if self.udp_stage_len >= TRP_UDP_SAMPLES_PER_PKT {
                            self.flush_udp_packet(flags);
                        }
                        self.udp_resample_phase += step;
                    }
                    self.udp_resample_phase -= 1.0;
                    self.udp_resample_last = s;
                }
            }
        }
    }

    fn flush_udp_packet(&mut self, flags: u8) {
        self.udp_stage_len = 0;
        let Some(sock) = &self.udp_socket else {
            return;
        };
        let ts_ms = self.udp_start.elapsed().as_millis() as u32;
        self.udp_buf.clear();
        self.udp_buf.extend_from_slice(&TRP_UDP_MAGIC.to_le_bytes());
        self.udp_buf.extend_from_slice(&self.udp_seq.to_le_bytes());
        self.udp_buf.extend_from_slice(&ts_ms.to_le_bytes());
        self.udp_buf.extend_from_slice(&48000u32.to_le_bytes());
        self.udp_buf.push(1); // mono
        self.udp_buf.push(1); // i16 LE
        self.udp_buf.push(flags);
        self.udp_buf.push(0); // reserved
        for &s in &self.udp_stage {
            self.udp_buf.extend_from_slice(&s.to_le_bytes());
        }
        let _ = sock.send_to(&self.udp_buf, &self.udp_target);
        self.udp_seq = self.udp_seq.wrapping_add(1);
        self.udp_packets_total += 1;
        self.udp_pkt_in_window += 1;
        if self.udp_pkt_window_start.elapsed() >= Duration::from_secs(1) {
            self.udp_pkt_per_sec = self.udp_pkt_in_window;
            self.udp_pkt_in_window = 0;
            self.udp_pkt_window_start = Instant::now();
        }
    }

    pub fn udp_stats(&self, is_live: bool) -> UdpStats {
        let pkt_s = if self.udp_pkt_window_start.elapsed() >= Duration::from_secs(2) {
            0
        } else {
            self.udp_pkt_per_sec
        };
        UdpStats {
            streaming: is_live && self.udp_enabled && !self.udp_target.is_empty(),
            target: self.udp_target.clone(),
            send_mode: if self.udp_send_raw {
                "raw".to_string()
            } else {
                "processed".to_string()
            },
            packets_sent: self.udp_packets_total,
            pkt_per_sec: pkt_s,
            last_seq: self.udp_seq,
        }
    }

    pub fn snapshot(&self, is_live: bool) -> TelemetryFrame {
        let mut wave = Vec::with_capacity(64);
        for i in 0..64 {
            let idx = (self.vis_idx + i * 4) & 255;
            wave.push(if is_live { self.vis_ring[idx] } else { 0.0 });
        }

        let mut bands = vec![0.0f32; 32];
        if is_live {
            for (b, slot) in bands.iter_mut().enumerate() {
                let mut acc = 0.0f32;
                let step = 1 + (b / 4);
                for k in 0..8 {
                    let s = self.vis_ring[(self.vis_idx + (b * 8 + k * step)) & 255];
                    acc += s.abs();
                }
                *slot = (acc / 4.5).clamp(0.0, 1.0);
            }
        }

        TelemetryFrame {
            is_live,
            in_peak: if is_live { self.rack.last_in_peak } else { 0.0 },
            out_peak: if is_live { self.rack.last_out_peak } else { 0.0 },
            is_clipping: is_live && self.rack.last_out_peak >= 0.985,
            bands,
            wave,
            stage_peaks: if is_live {
                self.rack.stage_peaks.to_vec()
            } else {
                vec![0.0; 10]
            },
        }
    }
}

enum AudioCmd {
    Start {
        mic_name: Option<String>,
        monitor_output: bool,
        native_feed: bool,
        reply: Sender<Result<(), String>>,
    },
    KillMonitor,
    Stop,
    MicTest {
        mic_name: Option<String>,
        params: RackParams,
        allow_playback: bool,
        reply: Sender<Result<MicTestResult, String>>,
    },
}

trait StoppableStream {
    fn stop_stream(&mut self);
}

#[cfg(target_os = "android")]
impl<D, F> StoppableStream for AudioStreamAsync<D, F>
where
    AudioStreamAsync<D, F>: AudioStream,
{
    fn stop_stream(&mut self) {
        let _ = self.stop_with_timeout(200_000_000);
        let _ = self.close();
    }
}

#[cfg(not(target_os = "android"))]
impl StoppableStream for Stream {
    fn stop_stream(&mut self) {}
}

pub struct NativeAudioEngine {
    pub shared: Arc<Mutex<SharedDspState>>,
    pcm_cons: Arc<Mutex<Option<CachingCons<Arc<HeapRb<i16>>>>>>,
    cmd_tx: Sender<AudioCmd>,
    pub is_live: bool,
    pub last_error: Option<String>,
}

impl NativeAudioEngine {
    pub fn new(initial: RackParams) -> Self {
        let shared = Arc::new(Mutex::new(SharedDspState::new(initial)));
        let pcm_cons = Arc::new(Mutex::new(None));
        let shared_thread = Arc::clone(&shared);
        let (cmd_tx, cmd_rx) = mpsc::channel::<AudioCmd>();

        std::thread::spawn(move || {
            let mut active_in: Option<Box<dyn StoppableStream>> = None;
            let mut active_out: Option<Box<dyn StoppableStream>> = None;
            while let Ok(cmd) = cmd_rx.recv() {
                match cmd {
                    AudioCmd::Stop => {
                        if let Some(mut s) = active_in.take() {
                            s.stop_stream();
                        }
                        if let Some(mut s) = active_out.take() {
                            s.stop_stream();
                        }
                        let mut st = shared_thread.lock();
                        st.native_feed_enabled = false;
                        st.pcm_prod = None;
                    }
                    AudioCmd::KillMonitor => {
                        if let Some(mut s) = active_out.take() {
                            s.stop_stream();
                        }
                    }
                    AudioCmd::Start {
                        mic_name,
                        monitor_output,
                        native_feed,
                        reply,
                    } => {
                        if let Some(mut s) = active_in.take() {
                            s.stop_stream();
                        }
                        if let Some(mut s) = active_out.take() {
                            s.stop_stream();
                        }
                        match start_platform_streams(
                            &shared_thread,
                            mic_name.as_deref(),
                            monitor_output,
                            native_feed,
                        ) {
                            Ok((in_s, out_opt)) => {
                                active_in = Some(in_s);
                                active_out = out_opt;
                                let _ = reply.send(Ok(()));
                            }
                            Err(e) => {
                                let _ = reply.send(Err(e));
                            }
                        }
                    }
                    AudioCmd::MicTest {
                        mic_name,
                        params,
                        allow_playback,
                        reply,
                    } => {
                        if let Some(mut s) = active_in.take() {
                            s.stop_stream();
                        }
                        if let Some(mut s) = active_out.take() {
                            s.stop_stream();
                        }
                        let res = execute_mic_test(mic_name.as_deref(), params, allow_playback);
                        let _ = reply.send(res);
                    }
                }
            }
        });

        Self {
            shared,
            pcm_cons,
            cmd_tx,
            is_live: false,
            last_error: None,
        }
    }

    pub fn list_inputs() -> Vec<String> {
        #[cfg(target_os = "android")]
        {
            mcboys_overlay::list_android_inputs()
        }
        #[cfg(not(target_os = "android"))]
        {
            let host = cpal::default_host();
            host.input_devices()
                .map(|it| it.filter_map(|d| d.name().ok()).collect())
                .unwrap_or_default()
        }
    }

    pub fn configure_udp(&mut self, enabled: bool, target: &str, send_mode: &str) {
        let mut st = self.shared.lock();
        st.udp_enabled = enabled;
        st.udp_target = target.trim().to_string();
        st.udp_send_raw = send_mode != "processed";
        st.udp_stage_len = 0;
        if enabled && st.udp_socket.is_none() {
            st.udp_socket = UdpSocket::bind("0.0.0.0:0").ok();
        }
        let _ = mcboys_overlay::set_wifi_lock(enabled);
    }

    pub fn start(
        &mut self,
        mic_name: Option<&str>,
        monitor_output: bool,
        native_feed: bool,
    ) -> Result<(), String> {
        self.stop();
        self.last_error = None;
        if native_feed {
            let rb = HeapRb::<i16>::new(48_000); // 1 second mono lock-free buffer
            let (prod, cons) = rb.split();
            self.shared.lock().pcm_prod = Some(prod);
            *self.pcm_cons.lock() = Some(cons);
        } else {
            self.shared.lock().pcm_prod = None;
            *self.pcm_cons.lock() = None;
        }
        let (reply_tx, reply_rx) = mpsc::channel();
        self.cmd_tx
            .send(AudioCmd::Start {
                mic_name: mic_name.map(|s| s.to_string()),
                monitor_output,
                native_feed,
                reply: reply_tx,
            })
            .map_err(|e| e.to_string())?;
        let res = reply_rx.recv().map_err(|e| e.to_string())?;
        match res {
            Ok(()) => {
                self.is_live = true;
                Ok(())
            }
            Err(e) => {
                self.last_error = Some(e.clone());
                Err(e)
            }
        }
    }

    #[cfg_attr(not(target_os = "android"), allow(dead_code))]
    pub fn pull_pcm_b64(&self, max_samples: usize) -> String {
        let want = max_samples.clamp(1, 2048);
        let mut guard = self.pcm_cons.lock();
        let Some(ref mut cons) = *guard else {
            return String::new();
        };
        let mut buf = [0i16; 2048];
        let mut count = 0;
        while count < want {
            match cons.try_pop() {
                Some(s) => {
                    buf[count] = s;
                    count += 1;
                }
                None => break,
            }
        }
        if count == 0 {
            return String::new();
        }
        encode_i16_le_base64(&buf[..count])
    }

    pub fn kill_monitor(&mut self) {
        let _ = self.cmd_tx.send(AudioCmd::KillMonitor);
    }

    pub fn stop(&mut self) {
        let _ = self.cmd_tx.send(AudioCmd::Stop);
        *self.pcm_cons.lock() = None;
        let _ = mcboys_overlay::set_wifi_lock(false);
        self.is_live = false;
    }

    pub fn run_mic_test(
        &mut self,
        mic_name: Option<&str>,
        params: RackParams,
        allow_playback: bool,
    ) -> Result<MicTestResult, String> {
        self.is_live = false;
        let (reply_tx, reply_rx) = mpsc::channel();
        self.cmd_tx
            .send(AudioCmd::MicTest {
                mic_name: mic_name.map(|s| s.to_string()),
                params,
                allow_playback,
                reply: reply_tx,
            })
            .map_err(|e| e.to_string())?;
        reply_rx.recv().map_err(|e| e.to_string())?
    }
}

pub fn discover_pc_relay() -> Result<String, String> {
    let sock = UdpSocket::bind("0.0.0.0:0").map_err(|e| e.to_string())?;
    sock.set_broadcast(true).map_err(|e| e.to_string())?;
    sock.set_read_timeout(Some(Duration::from_millis(1200)))
        .map_err(|e| e.to_string())?;

    let targets = [
        "255.255.255.255:48721",
        "192.168.42.255:48721",
        "192.168.43.255:48721",
        "192.168.137.255:48721",
        "192.168.1.255:48721",
        "192.168.0.255:48721",
    ];
    for t in targets {
        let _ = sock.send_to(b"TRPDISCOVER", t);
    }

    let mut buf = [0u8; 256];
    let deadline = Instant::now() + Duration::from_millis(1300);
    while Instant::now() < deadline {
        if let Ok((n, peer)) = sock.recv_from(&mut buf) {
            let msg = String::from_utf8_lossy(&buf[..n]);
            if let Some(rest) = msg.trim().strip_prefix("TRPHERE") {
                let advertised = rest.trim();
                let port = advertised
                    .rsplit_once(':')
                    .and_then(|(_, p)| p.parse::<u16>().ok())
                    .unwrap_or(48720);
                let host = match advertised.rsplit_once(':') {
                    Some((ip, _)) if ip != "0.0.0.0" && !ip.is_empty() => ip.to_string(),
                    _ => peer.ip().to_string(),
                };
                return Ok(format!("{host}:{port}"));
            }
        }
    }
    Err("No PC running MC BOYS MIC responded on UDP 48721 (ensure same Wi-Fi/hotspot/USB tether & firewall allows UDP 48720-48721)".to_string())
}

#[cfg_attr(not(target_os = "android"), allow(dead_code))]
fn encode_i16_le_base64(samples: &[i16]) -> String {
    const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let byte_len = samples.len() * 2;
    let mut out = String::with_capacity(((byte_len + 2) / 3) * 4);
    let bytes = |idx: usize| -> u8 {
        let s = samples[idx / 2].to_le_bytes();
        s[idx & 1]
    };
    let mut i = 0;
    while i < byte_len {
        let b0 = bytes(i);
        let b1 = if i + 1 < byte_len { bytes(i + 1) } else { 0 };
        let b2 = if i + 2 < byte_len { bytes(i + 2) } else { 0 };
        let n = ((b0 as u32) << 16) | ((b1 as u32) << 8) | (b2 as u32);
        out.push(TABLE[((n >> 18) & 63) as usize] as char);
        out.push(TABLE[((n >> 12) & 63) as usize] as char);
        out.push(if i + 1 < byte_len {
            TABLE[((n >> 6) & 63) as usize] as char
        } else {
            '='
        });
        out.push(if i + 2 < byte_len {
            TABLE[(n & 63) as usize] as char
        } else {
            '='
        });
        i += 3;
    }
    out
}

#[cfg(target_os = "android")]
fn parse_android_device_id(mic_name: Option<&str>) -> Option<i32> {
    let s = mic_name?;
    let start = s.rfind("[id:")?;
    let rest = &s[start + 4..];
    let end = rest.find(']')?;
    rest[..end].trim().parse::<i32>().ok().filter(|&id| id > 0)
}

#[cfg(target_os = "android")]
struct OboeCaptureCb {
    shared: Arc<Mutex<SharedDspState>>,
    monitor_prod: Option<CachingProd<Arc<HeapRb<f32>>>>,
    raw_buf: Vec<f32>,
    proc_buf: Vec<f32>,
}

#[cfg(target_os = "android")]
impl AudioInputCallback for OboeCaptureCb {
    type FrameType = (f32, Mono);

    fn on_audio_ready(
        &mut self,
        _audio_stream: &mut dyn AudioInputStreamSafe,
        audio_data: &[f32],
    ) -> DataCallbackResult {
        let mut offset = 0;
        let cap = self.proc_buf.len();
        while offset < audio_data.len() {
            let chunk_len = (audio_data.len() - offset).min(cap);
            self.raw_buf[..chunk_len].copy_from_slice(&audio_data[offset..offset + chunk_len]);
            self.proc_buf[..chunk_len].copy_from_slice(&audio_data[offset..offset + chunk_len]);
            if let Some(mut st) = self.shared.try_lock() {
                st.rack.process_in_place(&mut self.proc_buf[..chunk_len]);
                st.push_audio_frame(
                    &self.raw_buf[..chunk_len],
                    &self.proc_buf[..chunk_len],
                    self.monitor_prod.as_mut(),
                );
            }
            offset += chunk_len;
        }
        DataCallbackResult::Continue
    }
}

#[cfg(target_os = "android")]
struct OboeMonitorOutCb {
    cons: CachingCons<Arc<HeapRb<f32>>>,
    max_buf: usize,
}

#[cfg(target_os = "android")]
impl AudioOutputCallback for OboeMonitorOutCb {
    type FrameType = (f32, Mono);

    fn on_audio_ready(
        &mut self,
        _audio_stream: &mut dyn AudioOutputStreamSafe,
        audio_data: &mut [f32],
    ) -> DataCallbackResult {
        let occ = self.cons.occupied_len();
        if occ > self.max_buf {
            self.cons.skip(occ - self.max_buf);
        }
        for slot in audio_data.iter_mut() {
            *slot = self.cons.try_pop().unwrap_or(0.0).clamp(-1.0, 1.0);
        }
        DataCallbackResult::Continue
    }
}

#[cfg(target_os = "android")]
fn start_platform_streams(
    shared: &Arc<Mutex<SharedDspState>>,
    mic_name: Option<&str>,
    monitor_output: bool,
    native_feed: bool,
) -> Result<(Box<dyn StoppableStream>, Option<Box<dyn StoppableStream>>), String> {
    let dev_id = parse_android_device_id(mic_name);

    let presets = [
        InputPreset::Unprocessed,
        InputPreset::VoiceRecognition,
        InputPreset::Generic,
    ];
    let mut last_err = String::new();
    let mut opened: Option<AudioStreamAsync<Input, OboeCaptureCb>> = None;

    let (m_prod_holder, mut m_cons_holder) = if monitor_output {
        let rb2 = HeapRb::<f32>::new(48_000);
        let (p2, c2) = rb2.split();
        (Some(p2), Some(c2))
    } else {
        (None, None)
    };
    let mut m_prod_cell = m_prod_holder;

    'open_loop: for dev_opt in if dev_id.is_some() {
        vec![dev_id, None]
    } else {
        vec![None]
    } {
        for preset in presets {
            let prod_for_this = m_prod_cell.take();
            let mut builder = AudioStreamBuilder::default()
                .set_input()
                .set_mono()
                .set_f32()
                .set_sample_rate(48000)
                .set_performance_mode(PerformanceMode::LowLatency)
                .set_sharing_mode(SharingMode::Shared)
                .set_input_preset(preset);
            if let Some(id) = dev_opt {
                builder = builder.set_device_id(id);
            }
            let cb = OboeCaptureCb {
                shared: Arc::clone(shared),
                monitor_prod: prod_for_this,
                raw_buf: vec![0.0; 4096],
                proc_buf: vec![0.0; 4096],
            };
            match builder.set_callback(cb).open_stream() {
                Ok(stream) => {
                    opened = Some(stream);
                    break 'open_loop;
                }
                Err(e) => {
                    last_err = format!("preset={preset:?}: {e}");
                    if monitor_output {
                        let rb_next = HeapRb::<f32>::new(48_000);
                        let (p_next, c_next) = rb_next.split();
                        m_prod_cell = Some(p_next);
                        m_cons_holder = Some(c_next);
                    }
                }
            }
        }
    }

    let mut in_stream = opened.ok_or_else(|| format!("Oboe input open failed ({last_err})"))?;
    let actual_sr = in_stream.get_sample_rate().max(8000) as u32;
    let burst = in_stream.get_frames_per_burst();
    let buf_sz = in_stream.get_buffer_size_in_frames();
    let cap_sz = in_stream.get_buffer_capacity_in_frames();
    let preset_used = in_stream.get_input_preset();
    let api_used = in_stream.get_audio_api();
    let perf_used = in_stream.get_performance_mode();
    let share_used = in_stream.get_sharing_mode();
    let likely_mmap = in_stream.uses_aaudio() && burst > 0 && burst <= 192;

    {
        let mut st = shared.lock();
        st.sample_rate = actual_sr;
        st.rack.configure(actual_sr as f32);
        st.native_feed_enabled = native_feed;
    }

    mcboys_overlay::log_native_line(&format!(
        "[Oboe] sr={actual_sr}Hz burst={burst} buf={buf_sz}/{cap_sz} preset={preset_used:?} api={api_used:?} perf={perf_used:?} share={share_used:?} low_burst_mmap={likely_mmap} feed={native_feed}"
    ));

    let out_opt: Option<Box<dyn StoppableStream>> = if monitor_output {
        if let Some(cons2) = m_cons_holder {
            let max_buf = ((actual_sr as usize) * 20 / 1000).max(256);
            let mut out_stream = AudioStreamBuilder::default()
                .set_output()
                .set_mono()
                .set_f32()
                .set_sample_rate(actual_sr as i32)
                .set_performance_mode(PerformanceMode::LowLatency)
                .set_sharing_mode(SharingMode::Shared)
                .set_usage(Usage::Media)
                .set_content_type(ContentType::Music)
                .set_callback(OboeMonitorOutCb {
                    cons: cons2,
                    max_buf,
                })
                .open_stream()
                .map_err(|e| format!("Oboe monitor open failed: {e}"))?;
            out_stream
                .start()
                .map_err(|e| format!("Oboe monitor start failed: {e}"))?;
            Some(Box::new(out_stream))
        } else {
            None
        }
    } else {
        None
    };

    in_stream
        .start()
        .map_err(|e| format!("Oboe input start failed: {e}"))?;

    Ok((Box::new(in_stream), out_opt))
}

#[cfg(target_os = "android")]
struct OboeMicTestCapCb {
    buf: Arc<Mutex<Vec<f32>>>,
    target_len: usize,
    done: Arc<AtomicBool>,
}

#[cfg(target_os = "android")]
impl AudioInputCallback for OboeMicTestCapCb {
    type FrameType = (f32, Mono);

    fn on_audio_ready(
        &mut self,
        _audio_stream: &mut dyn AudioInputStreamSafe,
        audio_data: &[f32],
    ) -> DataCallbackResult {
        if let Some(mut g) = self.buf.try_lock() {
            let rem = self.target_len.saturating_sub(g.len());
            if rem == 0 {
                self.done.store(true, Ordering::Relaxed);
                return DataCallbackResult::Stop;
            }
            let take = rem.min(audio_data.len());
            g.extend_from_slice(&audio_data[..take]);
            if g.len() >= self.target_len {
                self.done.store(true, Ordering::Relaxed);
                return DataCallbackResult::Stop;
            }
        }
        DataCallbackResult::Continue
    }
}

#[cfg(target_os = "android")]
struct OboePlaySliceCb {
    samples: Arc<Vec<f32>>,
    pos: usize,
    done: Arc<AtomicBool>,
}

#[cfg(target_os = "android")]
impl AudioOutputCallback for OboePlaySliceCb {
    type FrameType = (f32, Mono);

    fn on_audio_ready(
        &mut self,
        _audio_stream: &mut dyn AudioOutputStreamSafe,
        audio_data: &mut [f32],
    ) -> DataCallbackResult {
        for slot in audio_data.iter_mut() {
            if self.pos < self.samples.len() {
                *slot = self.samples[self.pos].clamp(-1.0, 1.0);
                self.pos += 1;
            } else {
                *slot = 0.0;
            }
        }
        if self.pos >= self.samples.len() {
            self.done.store(true, Ordering::Relaxed);
            DataCallbackResult::Stop
        } else {
            DataCallbackResult::Continue
        }
    }
}

#[cfg(target_os = "android")]
fn execute_mic_test(
    mic_name: Option<&str>,
    params: RackParams,
    allow_playback: bool,
) -> Result<MicTestResult, String> {
    let dev_id = parse_android_device_id(mic_name);
    let device_name = mic_name
        .map(|s| s.to_string())
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| mcboys_overlay::get_active_input_route());

    let target_len = 48_000 * 3;
    let cap_buf = Arc::new(Mutex::new(Vec::<f32>::with_capacity(target_len)));
    let done = Arc::new(AtomicBool::new(false));

    let presets = [
        InputPreset::Unprocessed,
        InputPreset::VoiceRecognition,
        InputPreset::Generic,
    ];
    let mut in_stream = None;
    let mut err_str = String::new();
    for preset in presets {
        let mut builder = AudioStreamBuilder::default()
            .set_input()
            .set_mono()
            .set_f32()
            .set_sample_rate(48000)
            .set_performance_mode(PerformanceMode::LowLatency)
            .set_sharing_mode(SharingMode::Shared)
            .set_input_preset(preset);
        if let Some(id) = dev_id {
            builder = builder.set_device_id(id);
        }
        match builder
            .set_callback(OboeMicTestCapCb {
                buf: Arc::clone(&cap_buf),
                target_len,
                done: Arc::clone(&done),
            })
            .open_stream()
        {
            Ok(s) => {
                in_stream = Some(s);
                break;
            }
            Err(e) => err_str = format!("{e}"),
        }
    }

    let mut stream = in_stream.ok_or_else(|| format!("Mic Test Oboe open failed: {err_str}"))?;
    let sr = stream.get_sample_rate().max(8000) as u32;
    mcboys_overlay::log_native_line(&format!(
        "[MicTest] sr={sr}Hz burst={} preset={:?} api={:?}",
        stream.get_frames_per_burst(),
        stream.get_input_preset(),
        stream.get_audio_api()
    ));
    stream.start().map_err(|e| format!("Mic Test start failed: {e}"))?;

    let deadline = Instant::now() + Duration::from_millis(3300);
    while !done.load(Ordering::Relaxed) && Instant::now() < deadline {
        std::thread::sleep(Duration::from_millis(50));
    }
    let _ = stream.stop_with_timeout(200_000_000);
    let _ = stream.close();
    drop(stream);

    let mut samples = cap_buf.lock().clone();
    if samples.is_empty() {
        return Err("No audio samples captured (check RECORD_AUDIO permission)".to_string());
    }

    let in_peak = samples.iter().fold(0.0f32, |m, &s| m.max(s.abs()));
    let in_rms =
        (samples.iter().map(|&s| (s as f64) * (s as f64)).sum::<f64>() / samples.len() as f64).sqrt() as f32;

    let mut rack = McBoysRack::new_boxed(sr as f32);
    rack.params = params;
    for chunk in samples.chunks_mut(256) {
        rack.process_in_place(chunk);
    }

    let out_peak = samples.iter().fold(0.0f32, |m, &s| m.max(s.abs()));
    let out_rms =
        (samples.iter().map(|&s| (s as f64) * (s as f64)).sum::<f64>() / samples.len() as f64).sqrt() as f32;

    let mut played_on_headphones = false;
    let mut note = if allow_playback {
        "Headphones connected — playback queued.".to_string()
    } else {
        "Headphones NOT connected — playback blocked to protect speaker/prevent feedback.".to_string()
    };

    if allow_playback {
        let play_done = Arc::new(AtomicBool::new(false));
        let play_arc = Arc::new(samples);
        if let Ok(mut out_s) = AudioStreamBuilder::default()
            .set_output()
            .set_mono()
            .set_f32()
            .set_sample_rate(sr as i32)
            .set_performance_mode(PerformanceMode::LowLatency)
            .set_sharing_mode(SharingMode::Shared)
            .set_usage(Usage::Media)
            .set_content_type(ContentType::Music)
            .set_callback(OboePlaySliceCb {
                samples: Arc::clone(&play_arc),
                pos: 0,
                done: Arc::clone(&play_done),
            })
            .open_stream()
        {
            if out_s.start().is_ok() {
                played_on_headphones = true;
                let p_deadline = Instant::now() + Duration::from_millis(3300);
                while !play_done.load(Ordering::Relaxed) && Instant::now() < p_deadline {
                    std::thread::sleep(Duration::from_millis(50));
                }
                let _ = out_s.stop_with_timeout(200_000_000);
                let _ = out_s.close();
                note = "3s effect test completed & played back on headphones.".to_string();
            }
        }
    }

    Ok(MicTestResult {
        sample_rate: sr,
        device_name,
        in_rms,
        in_peak,
        out_rms,
        out_peak,
        played_on_headphones,
        note,
    })
}

#[cfg(not(target_os = "android"))]
fn find_input_device(mic_name: Option<&str>) -> Result<cpal::Device, String> {
    let host = cpal::default_host();
    mic_name
        .and_then(|n| {
            host.input_devices()
                .ok()
                .and_then(|mut it| it.find(|d| d.name().ok().as_deref() == Some(n)))
        })
        .or_else(|| host.default_input_device())
        .ok_or_else(|| "No microphone device found".to_string())
}

#[cfg(not(target_os = "android"))]
fn start_platform_streams(
    shared: &Arc<Mutex<SharedDspState>>,
    mic_name: Option<&str>,
    monitor_output: bool,
    native_feed: bool,
) -> Result<(Box<dyn StoppableStream>, Option<Box<dyn StoppableStream>>), String> {
    let host = cpal::default_host();
    let in_dev = find_input_device(mic_name)?;
    let in_cfg_sup = in_dev.default_input_config().map_err(|e| e.to_string())?;
    let in_sr = in_cfg_sup.sample_rate().0;
    let in_ch = in_cfg_sup.channels().max(1) as usize;

    {
        let mut st = shared.lock();
        st.sample_rate = in_sr;
        st.rack.configure(in_sr as f32);
        st.native_feed_enabled = native_feed;
    }

    let rb = HeapRb::<f32>::new((in_sr as usize).max(8192));
    let (mut prod, mut cons) = rb.split();
    let max_buf = ((in_sr as usize) * 20 / 1000).max(256);

    let shared_in = Arc::clone(shared);
    let mut raw_scratch = Vec::<f32>::with_capacity(8192);
    let mut scratch = Vec::<f32>::with_capacity(8192);
    let in_cfg: StreamConfig = in_cfg_sup.clone().into();

    let in_stream = match in_cfg_sup.sample_format() {
        SampleFormat::F32 => in_dev.build_input_stream(
            &in_cfg,
            move |data: &[f32], _| {
                let frames = data.len() / in_ch;
                raw_scratch.resize(frames, 0.0);
                scratch.resize(frames, 0.0);
                for f in 0..frames {
                    let mut sum = 0.0f32;
                    for c in 0..in_ch {
                        sum += data[f * in_ch + c];
                    }
                    let v = sum / in_ch as f32;
                    raw_scratch[f] = v;
                    scratch[f] = v;
                }
                let m_opt = if monitor_output { Some(&mut prod) } else { None };
                if let Some(mut st) = shared_in.try_lock() {
                    st.rack.process_in_place(&mut scratch);
                    st.push_audio_frame(&raw_scratch, &scratch, m_opt);
                }
            },
            |_| {},
            None,
        ),
        SampleFormat::I16 => in_dev.build_input_stream(
            &in_cfg,
            move |data: &[i16], _| {
                let frames = data.len() / in_ch;
                raw_scratch.resize(frames, 0.0);
                scratch.resize(frames, 0.0);
                for f in 0..frames {
                    let mut sum = 0.0f32;
                    for c in 0..in_ch {
                        sum += data[f * in_ch + c] as f32 / 32768.0;
                    }
                    let v = sum / in_ch as f32;
                    raw_scratch[f] = v;
                    scratch[f] = v;
                }
                let m_opt = if monitor_output { Some(&mut prod) } else { None };
                if let Some(mut st) = shared_in.try_lock() {
                    st.rack.process_in_place(&mut scratch);
                    st.push_audio_frame(&raw_scratch, &scratch, m_opt);
                }
            },
            |_| {},
            None,
        ),
        _ => return Err("Unsupported microphone sample format".to_string()),
    }
    .map_err(|e| e.to_string())?;

    let out_stream_opt: Option<Box<dyn StoppableStream>> = if monitor_output {
        let out_dev = host
            .default_output_device()
            .ok_or_else(|| "No output device found".to_string())?;
        let out_cfg_sup = out_dev.default_output_config().map_err(|e| e.to_string())?;
        let out_sr = out_cfg_sup.sample_rate().0;
        let out_ch = out_cfg_sup.channels().max(1) as usize;
        let out_cfg: StreamConfig = out_cfg_sup.clone().into();
        let ratio = in_sr as f64 / out_sr as f64;
        let mut frac = 0.0f64;
        let mut last_s = 0.0f32;
        let mut curr_s = 0.0f32;

        let out_s = match out_cfg_sup.sample_format() {
            SampleFormat::F32 => out_dev.build_output_stream(
                &out_cfg,
                move |data: &mut [f32], _| {
                    let occ = cons.occupied_len();
                    if occ > max_buf {
                        cons.skip(occ - max_buf);
                    }
                    for frame in data.chunks_exact_mut(out_ch) {
                        let s = if in_sr == out_sr {
                            cons.try_pop().unwrap_or(0.0)
                        } else {
                            while frac >= 1.0 {
                                last_s = curr_s;
                                curr_s = cons.try_pop().unwrap_or(0.0);
                                frac -= 1.0;
                            }
                            let interp = last_s + (curr_s - last_s) * frac as f32;
                            frac += ratio;
                            interp
                        };
                        for ch in frame {
                            *ch = s;
                        }
                    }
                },
                |_| {},
                None,
            ),
            SampleFormat::I16 => out_dev.build_output_stream(
                &out_cfg,
                move |data: &mut [i16], _| {
                    let occ = cons.occupied_len();
                    if occ > max_buf {
                        cons.skip(occ - max_buf);
                    }
                    for frame in data.chunks_exact_mut(out_ch) {
                        let s = (if in_sr == out_sr {
                            cons.try_pop().unwrap_or(0.0)
                        } else {
                            while frac >= 1.0 {
                                last_s = curr_s;
                                curr_s = cons.try_pop().unwrap_or(0.0);
                                frac -= 1.0;
                            }
                            let interp = last_s + (curr_s - last_s) * frac as f32;
                            frac += ratio;
                            interp
                        })
                        .clamp(-1.0, 1.0);
                        let i = (s * 32767.0) as i16;
                        for ch in frame {
                            *ch = i;
                        }
                    }
                },
                |_| {},
                None,
            ),
            _ => return Err("Unsupported output format".to_string()),
        }
        .map_err(|e| e.to_string())?;
        out_s.play().map_err(|e| e.to_string())?;
        Some(Box::new(out_s))
    } else {
        None
    };

    in_stream.play().map_err(|e| e.to_string())?;
    Ok((Box::new(in_stream), out_stream_opt))
}

#[cfg(not(target_os = "android"))]
fn execute_mic_test(
    mic_name: Option<&str>,
    params: RackParams,
    allow_playback: bool,
) -> Result<MicTestResult, String> {
    let in_dev = find_input_device(mic_name)?;
    let device_name = mic_name
        .map(|s| s.to_string())
        .or_else(|| in_dev.name().ok())
        .unwrap_or_else(|| "Default Microphone".to_string());
    let in_cfg_sup = in_dev.default_input_config().map_err(|e| e.to_string())?;
    let sr = in_cfg_sup.sample_rate().0;
    let ch = in_cfg_sup.channels().max(1) as usize;
    let target_len = (sr as usize) * 3;
    let cap_buf = Arc::new(Mutex::new(Vec::<f32>::with_capacity(target_len)));
    let cap_clone = Arc::clone(&cap_buf);
    let in_cfg: StreamConfig = in_cfg_sup.clone().into();

    let in_stream = match in_cfg_sup.sample_format() {
        SampleFormat::F32 => in_dev.build_input_stream(
            &in_cfg,
            move |data: &[f32], _| {
                let mut g = cap_clone.lock();
                if g.len() >= target_len {
                    return;
                }
                for frame in data.chunks_exact(ch) {
                    if g.len() >= target_len {
                        break;
                    }
                    let sum: f32 = frame.iter().copied().sum();
                    g.push(sum / ch as f32);
                }
            },
            |_| {},
            None,
        ),
        SampleFormat::I16 => in_dev.build_input_stream(
            &in_cfg,
            move |data: &[i16], _| {
                let mut g = cap_clone.lock();
                if g.len() >= target_len {
                    return;
                }
                for frame in data.chunks_exact(ch) {
                    if g.len() >= target_len {
                        break;
                    }
                    let sum: f32 = frame.iter().map(|&v| v as f32 / 32768.0).sum();
                    g.push(sum / ch as f32);
                }
            },
            |_| {},
            None,
        ),
        _ => return Err("Unsupported microphone format for Mic Test".to_string()),
    }
    .map_err(|e| e.to_string())?;

    in_stream.play().map_err(|e| e.to_string())?;
    std::thread::sleep(Duration::from_millis(3100));
    drop(in_stream);

    let mut samples = cap_buf.lock().clone();
    if samples.is_empty() {
        return Err("No audio samples captured (check mic permission)".to_string());
    }

    let in_peak = samples.iter().fold(0.0f32, |m, &s| m.max(s.abs()));
    let in_rms =
        (samples.iter().map(|&s| (s as f64) * (s as f64)).sum::<f64>() / samples.len() as f64).sqrt() as f32;

    let mut rack = McBoysRack::new_boxed(sr as f32);
    rack.params = params;
    for chunk in samples.chunks_mut(256) {
        rack.process_in_place(chunk);
    }

    let out_peak = samples.iter().fold(0.0f32, |m, &s| m.max(s.abs()));
    let out_rms =
        (samples.iter().map(|&s| (s as f64) * (s as f64)).sum::<f64>() / samples.len() as f64).sqrt() as f32;

    let mut played_on_headphones = false;
    let mut note = if allow_playback {
        "Playing processed 3s sample on headphones...".to_string()
    } else {
        "Headphones not connected — playback skipped to block phone speaker feedback.".to_string()
    };

    if allow_playback {
        let host = cpal::default_host();
        if let Some(out_dev) = host.default_output_device() {
            if let Ok(out_cfg_sup) = out_dev.default_output_config() {
                let out_sr = out_cfg_sup.sample_rate().0;
                let out_ch = out_cfg_sup.channels().max(1) as usize;
                let out_cfg: StreamConfig = out_cfg_sup.clone().into();
                let ratio = sr as f64 / out_sr as f64;
                let mut pos = 0.0f64;
                let play_data = Arc::new(samples);
                let pd = Arc::clone(&play_data);
                let out_res = match out_cfg_sup.sample_format() {
                    SampleFormat::F32 => out_dev.build_output_stream(
                        &out_cfg,
                        move |data: &mut [f32], _| {
                            for frame in data.chunks_exact_mut(out_ch) {
                                let idx = pos as usize;
                                let s = pd.get(idx).copied().unwrap_or(0.0).clamp(-1.0, 1.0);
                                pos += ratio;
                                for c in frame {
                                    *c = s;
                                }
                            }
                        },
                        |_| {},
                        None,
                    ),
                    SampleFormat::I16 => out_dev.build_output_stream(
                        &out_cfg,
                        move |data: &mut [i16], _| {
                            for frame in data.chunks_exact_mut(out_ch) {
                                let idx = pos as usize;
                                let s = pd.get(idx).copied().unwrap_or(0.0).clamp(-1.0, 1.0);
                                pos += ratio;
                                let i = (s * 32767.0) as i16;
                                for c in frame {
                                    *c = i;
                                }
                            }
                        },
                        |_| {},
                        None,
                    ),
                    _ => Err(cpal::BuildStreamError::StreamConfigNotSupported),
                };
                if let Ok(os) = out_res {
                    if os.play().is_ok() {
                        played_on_headphones = true;
                        std::thread::sleep(Duration::from_millis(3100));
                        drop(os);
                        note = "3s effect test completed (captured & played back on headphones)."
                            .to_string();
                    }
                }
            }
        }
    }

    Ok(MicTestResult {
        sample_rate: sr,
        device_name,
        in_rms,
        in_peak,
        out_rms,
        out_peak,
        played_on_headphones,
        note,
    })
}
