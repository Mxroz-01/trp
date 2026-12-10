use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use cpal::{SampleFormat, Stream, StreamConfig};
use mcboys_dsp::params::RackParams;
use mcboys_dsp::McBoysRack;
use parking_lot::Mutex;
use ringbuf::traits::{Consumer, Observer, Producer, Split};
use ringbuf::HeapRb;
use serde::Serialize;
use std::net::UdpSocket;
use std::sync::mpsc::{self, Sender};
use std::sync::Arc;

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
    pub udp_buf: Vec<u8>,
    pub sample_rate: u32,
}

impl SharedDspState {
    pub fn new(initial: RackParams) -> Self {
        let mut rack = McBoysRack::new_boxed(48000.0);
        rack.params = initial;
        Self {
            rack,
            vis_ring: [0.0; 256],
            vis_idx: 0,
            udp_socket: None,
            udp_target: String::new(),
            udp_enabled: false,
            udp_buf: Vec::with_capacity(8192),
            sample_rate: 48000,
        }
    }

    pub fn push_vis(&mut self, samples: &[f32]) {
        for &s in samples {
            self.vis_ring[self.vis_idx] = s;
            self.vis_idx = (self.vis_idx + 1) & 255;
        }
        if self.udp_enabled && !self.udp_target.is_empty() {
            if let Some(sock) = &self.udp_socket {
                // Packet format: [b"TRP1", sample_rate_u32_le, i16_le_mono_samples...]
                self.udp_buf.clear();
                self.udp_buf.extend_from_slice(b"TRP1");
                self.udp_buf.extend_from_slice(&self.sample_rate.to_le_bytes());
                for &s in samples {
                    let pcm = (s.clamp(-1.0, 1.0) * 32767.0) as i16;
                    self.udp_buf.extend_from_slice(&pcm.to_le_bytes());
                }
                let _ = sock.send_to(&self.udp_buf, &self.udp_target);
            }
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

pub struct NativeAudioEngine {
    pub shared: Arc<Mutex<SharedDspState>>,
    cmd_tx: Sender<AudioCmd>,
    pub is_live: bool,
    pub last_error: Option<String>,
}

impl NativeAudioEngine {
    pub fn new(initial: RackParams) -> Self {
        let shared = Arc::new(Mutex::new(SharedDspState::new(initial)));
        let shared_thread = Arc::clone(&shared);
        let (cmd_tx, cmd_rx) = mpsc::channel::<AudioCmd>();

        std::thread::spawn(move || {
            let mut active_in: Option<Stream> = None;
            let mut active_out: Option<Stream> = None;
            while let Ok(cmd) = cmd_rx.recv() {
                match cmd {
                    AudioCmd::Stop => {
                        active_in = None;
                        active_out = None;
                    }
                    AudioCmd::KillMonitor => {
                        active_out = None;
                    }
                    AudioCmd::Start {
                        mic_name,
                        monitor_output,
                        reply,
                    } => {
                        active_in = None;
                        active_out = None;
                        match start_cpal_streams(&shared_thread, mic_name.as_deref(), monitor_output) {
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
                        let was_in = active_in.take();
                        let was_out = active_out.take();
                        drop(was_in);
                        drop(was_out);
                        let res = execute_mic_test(mic_name.as_deref(), params, allow_playback);
                        let _ = reply.send(res);
                    }
                }
            }
        });

        Self {
            shared,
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

    pub fn configure_udp(&mut self, enabled: bool, target: &str) {
        let mut st = self.shared.lock();
        st.udp_enabled = enabled;
        st.udp_target = target.trim().to_string();
        if enabled && st.udp_socket.is_none() {
            st.udp_socket = UdpSocket::bind("0.0.0.0:0").ok();
        }
    }

    pub fn start(&mut self, mic_name: Option<&str>, monitor_output: bool) -> Result<(), String> {
        self.stop();
        self.last_error = None;
        let (reply_tx, reply_rx) = mpsc::channel();
        self.cmd_tx
            .send(AudioCmd::Start {
                mic_name: mic_name.map(|s| s.to_string()),
                monitor_output,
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

    pub fn kill_monitor(&mut self) {
        let _ = self.cmd_tx.send(AudioCmd::KillMonitor);
    }

    pub fn stop(&mut self) {
        let _ = self.cmd_tx.send(AudioCmd::Stop);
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

fn start_cpal_streams(
    shared: &Arc<Mutex<SharedDspState>>,
    mic_name: Option<&str>,
    monitor_output: bool,
) -> Result<(Stream, Option<Stream>), String> {
    let host = cpal::default_host();
    let in_dev = find_input_device(mic_name)?;
    let in_cfg_sup = in_dev.default_input_config().map_err(|e| e.to_string())?;
    let in_sr = in_cfg_sup.sample_rate().0;
    let in_ch = in_cfg_sup.channels().max(1) as usize;

    {
        let mut st = shared.lock();
        st.sample_rate = in_sr;
        st.rack.configure(in_sr as f32);
    }

    let rb = HeapRb::<f32>::new((in_sr as usize).max(8192));
    let (mut prod, mut cons) = rb.split();
    let max_buf = ((in_sr as usize) * 20 / 1000).max(256);

    let shared_in = Arc::clone(shared);
    let mut scratch = Vec::<f32>::with_capacity(8192);
    let in_cfg: StreamConfig = in_cfg_sup.clone().into();

    let in_stream = match in_cfg_sup.sample_format() {
        SampleFormat::F32 => in_dev.build_input_stream(
            &in_cfg,
            move |data: &[f32], _| {
                let frames = data.len() / in_ch;
                scratch.resize(frames, 0.0);
                for f in 0..frames {
                    let mut sum = 0.0f32;
                    for c in 0..in_ch {
                        sum += data[f * in_ch + c];
                    }
                    scratch[f] = sum / in_ch as f32;
                }
                if let Some(mut st) = shared_in.try_lock() {
                    st.rack.process_in_place(&mut scratch);
                    st.push_vis(&scratch);
                }
                if monitor_output {
                    for &s in &scratch {
                        let _ = prod.try_push(s);
                    }
                }
            },
            |_| {},
            None,
        ),
        SampleFormat::I16 => in_dev.build_input_stream(
            &in_cfg,
            move |data: &[i16], _| {
                let frames = data.len() / in_ch;
                scratch.resize(frames, 0.0);
                for f in 0..frames {
                    let mut sum = 0.0f32;
                    for c in 0..in_ch {
                        sum += data[f * in_ch + c] as f32 / 32768.0;
                    }
                    scratch[f] = sum / in_ch as f32;
                }
                if let Some(mut st) = shared_in.try_lock() {
                    st.rack.process_in_place(&mut scratch);
                    st.push_vis(&scratch);
                }
                if monitor_output {
                    for &s in &scratch {
                        let _ = prod.try_push(s);
                    }
                }
            },
            |_| {},
            None,
        ),
        _ => return Err("Unsupported microphone sample format".to_string()),
    }
    .map_err(|e| e.to_string())?;

    let out_stream_opt = if monitor_output {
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
        Some(out_s)
    } else {
        None
    };

    in_stream.play().map_err(|e| e.to_string())?;
    Ok((in_stream, out_stream_opt))
}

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
    let target_len = (sr as usize) * 3; // 3 seconds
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
    std::thread::sleep(std::time::Duration::from_millis(3100));
    drop(in_stream);

    let mut samples = cap_buf.lock().clone();
    if samples.is_empty() {
        return Err("No audio samples captured (check mic permission)".to_string());
    }

    let in_peak = samples.iter().fold(0.0f32, |m, &s| m.max(s.abs()));
    let in_rms = (samples.iter().map(|&s| (s as f64) * (s as f64)).sum::<f64>() / samples.len() as f64).sqrt() as f32;

    let mut rack = McBoysRack::new_boxed(sr as f32);
    rack.params = params;
    for chunk in samples.chunks_mut(256) {
        rack.process_in_place(chunk);
    }

    let out_peak = samples.iter().fold(0.0f32, |m, &s| m.max(s.abs()));
    let out_rms = (samples.iter().map(|&s| (s as f64) * (s as f64)).sum::<f64>() / samples.len() as f64).sqrt() as f32;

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
                        std::thread::sleep(std::time::Duration::from_millis(3100));
                        drop(os);
                        note = "3s effect test completed (captured & played back on headphones).".to_string();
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
