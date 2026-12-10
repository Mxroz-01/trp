#![cfg_attr(all(not(feature = "std"), target_arch = "wasm32"), no_std)]

extern crate alloc;

pub mod biquad;
pub mod params;

use alloc::boxed::Box;
use biquad::Biquad;
use libm::{cos, cosf, expf, floorf, powf, roundf, sin, sinf};
use params::RackParams;

const PITCH_BUF_LEN: usize = 8192;
const COMB_BUF_LEN: usize = 4096;

#[cfg(all(not(feature = "std"), target_arch = "wasm32"))]
mod wasm_alloc {
    use core::alloc::{GlobalAlloc, Layout};
    use core::cell::UnsafeCell;
    use core::panic::PanicInfo;

    const BLOCK_SIZE: usize = 1024;
    const NUM_BLOCKS: usize = 512; // 512 KiB pre-sized reusable block bitmap pool
    const _: () = assert!(
        core::mem::size_of::<super::McBoysRack>() <= BLOCK_SIZE,
        "McBoysRack header exceeded one slab block"
    );
    const _: () = assert!(
        (super::PITCH_BUF_LEN * 4 + super::COMB_BUF_LEN * 4 + 4096) < BLOCK_SIZE * 128,
        "DSP ring buffers exceed pre-sized pool budget"
    );

    #[repr(align(16))]
    struct Slab {
        buf: UnsafeCell<[u8; BLOCK_SIZE * NUM_BLOCKS]>,
        bitmap: UnsafeCell<[u64; NUM_BLOCKS / 64]>,
    }
    unsafe impl Sync for Slab {}

    static SLAB: Slab = Slab {
        buf: UnsafeCell::new([0; BLOCK_SIZE * NUM_BLOCKS]),
        bitmap: UnsafeCell::new([0; NUM_BLOCKS / 64]),
    };

    struct BitmapAlloc;

    #[global_allocator]
    static ALLOC: BitmapAlloc = BitmapAlloc;

    impl BitmapAlloc {
        #[inline]
        fn is_used(map: &[u64], idx: usize) -> bool {
            (map[idx >> 6] & (1u64 << (idx & 63))) != 0
        }
        #[inline]
        fn set_used(map: &mut [u64], idx: usize, v: bool) {
            if v {
                map[idx >> 6] |= 1u64 << (idx & 63);
            } else {
                map[idx >> 6] &= !(1u64 << (idx & 63));
            }
        }
    }

    unsafe impl GlobalAlloc for BitmapAlloc {
        unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
            let need = layout.size().max(layout.align()).div_ceil(BLOCK_SIZE).max(1);
            let map = &mut *SLAB.bitmap.get();
            let mut run = 0usize;
            for i in 0..NUM_BLOCKS {
                if !Self::is_used(map, i) {
                    run += 1;
                    if run == need {
                        let start = i + 1 - need;
                        for b in start..=i {
                            Self::set_used(map, b, true);
                        }
                        return (*SLAB.buf.get()).as_mut_ptr().add(start * BLOCK_SIZE);
                    }
                } else {
                    run = 0;
                }
            }
            core::ptr::null_mut()
        }

        unsafe fn dealloc(&self, ptr: *mut u8, layout: Layout) {
            let base = (*SLAB.buf.get()).as_ptr() as usize;
            let off = (ptr as usize).saturating_sub(base);
            let start = off / BLOCK_SIZE;
            let need = layout.size().max(layout.align()).div_ceil(BLOCK_SIZE).max(1);
            let map = &mut *SLAB.bitmap.get();
            for b in start..(start + need).min(NUM_BLOCKS) {
                Self::set_used(map, b, false);
            }
        }
    }

    struct SyncIoBuf(UnsafeCell<[f32; 4096]>);
    unsafe impl Sync for SyncIoBuf {}

    static IO_BUF: SyncIoBuf = SyncIoBuf(UnsafeCell::new([0.0; 4096]));

    pub unsafe fn static_io_ptr(len: usize) -> *mut f32 {
        if len <= 4096 {
            (*IO_BUF.0.get()).as_mut_ptr()
        } else {
            core::ptr::null_mut()
        }
    }

    #[panic_handler]
    fn panic(_: &PanicInfo) -> ! {
        core::arch::wasm32::unreachable()
    }
}

pub struct McBoysRack {
    pub params: RackParams,
    pub sample_rate: f32,
    pub last_in_peak: f32,
    pub last_out_peak: f32,
    pub stage_peaks: [f32; 10],

    dc_x1: f32,
    dc_y1: f32,
    gate_env: f32,

    od_lp1: f32,
    od_lp2: f32,
    od_lp3: f32,

    held: f32,
    sr_cnt: f32,

    rm_phase: f64,
    ap_a: [f32; 4],
    ap_b: [f32; 4],
    prev_a: f32,
    prev_b: f32,

    low_shelf: Biquad,
    sub_lp: Biquad,
    last_shelf_db: f32,
    bass_prev_sign: f32,
    bass_sub_phase: f32,
    bass_env: f32,

    xo_lp: [Biquad; 3],
    xo_hp: [Biquad; 3],
    mb_env: [f32; 4],

    pitch_ring: Box<[f32]>,
    pitch_wr: usize,
    pitch_ph: f32,
    fmt_body: Biquad,
    fmt_air: Biquad,
    last_formant: f32,

    comb_buf: Box<[f32]>,
    comb_wr: usize,

    rng: u32,
    b0: f32,
    b1: f32,
    b2: f32,
    noise_env: f32,
}

impl McBoysRack {
    pub fn new_boxed(sample_rate: f32) -> Box<Self> {
        let mut r = Box::new(Self {
            params: RackParams::default(),
            sample_rate: sample_rate.max(8000.0),
            last_in_peak: 0.0,
            last_out_peak: 0.0,
            stage_peaks: [0.0; 10],
            dc_x1: 0.0,
            dc_y1: 0.0,
            gate_env: 0.0,
            od_lp1: 0.0,
            od_lp2: 0.0,
            od_lp3: 0.0,
            held: 0.0,
            sr_cnt: 0.0,
            rm_phase: 0.0,
            ap_a: [0.0; 4],
            ap_b: [0.0; 4],
            prev_a: 0.0,
            prev_b: 0.0,
            low_shelf: Biquad::identity(),
            sub_lp: Biquad::identity(),
            last_shelf_db: -99.0,
            bass_prev_sign: 0.0,
            bass_sub_phase: 1.0,
            bass_env: 0.0,
            xo_lp: [Biquad::identity(); 3],
            xo_hp: [Biquad::identity(); 3],
            mb_env: [0.0; 4],
            pitch_ring: alloc::vec![0.0; PITCH_BUF_LEN].into_boxed_slice(),
            pitch_wr: 0,
            pitch_ph: 0.0,
            fmt_body: Biquad::identity(),
            fmt_air: Biquad::identity(),
            last_formant: 999.0,
            comb_buf: alloc::vec![0.0; COMB_BUF_LEN].into_boxed_slice(),
            comb_wr: 0,
            rng: 0x1357_9BDF,
            b0: 0.0,
            b1: 0.0,
            b2: 0.0,
            noise_env: 0.0,
        });
        r.configure(sample_rate);
        r
    }

    pub fn configure(&mut self, sample_rate: f32) {
        let sr = sample_rate.max(8000.0);
        self.sample_rate = sr;
        self.sub_lp.set_low_pass(sr, 140.0, 0.8);
        self.xo_lp[0].set_low_pass(sr, 180.0, 0.707);
        self.xo_hp[0].set_high_pass(sr, 180.0, 0.707);
        self.xo_lp[1].set_low_pass(sr, 950.0, 0.707);
        self.xo_hp[1].set_high_pass(sr, 950.0, 0.707);
        self.xo_lp[2].set_low_pass(sr, 3600.0, 0.707);
        self.xo_hp[2].set_high_pass(sr, 3600.0, 0.707);
        self.reset();
    }

    pub fn reset(&mut self) {
        self.dc_x1 = 0.0;
        self.dc_y1 = 0.0;
        self.gate_env = 0.0;
        self.od_lp1 = 0.0;
        self.od_lp2 = 0.0;
        self.od_lp3 = 0.0;
        self.held = 0.0;
        self.sr_cnt = 0.0;
        self.rm_phase = 0.0;
        self.ap_a.fill(0.0);
        self.ap_b.fill(0.0);
        self.prev_a = 0.0;
        self.prev_b = 0.0;
        self.low_shelf.reset();
        self.sub_lp.reset();
        self.last_shelf_db = -99.0;
        self.bass_prev_sign = 0.0;
        self.bass_sub_phase = 1.0;
        self.bass_env = 0.0;
        for f in &mut self.xo_lp { f.reset(); }
        for f in &mut self.xo_hp { f.reset(); }
        self.mb_env.fill(0.0);
        self.pitch_ring.fill(0.0);
        self.pitch_wr = 0;
        self.pitch_ph = 0.0;
        self.fmt_body.reset();
        self.fmt_air.reset();
        self.last_formant = 999.0;
        self.comb_buf.fill(0.0);
        self.comb_wr = 0;
        self.b0 = 0.0;
        self.b1 = 0.0;
        self.b2 = 0.0;
        self.noise_env = 0.0;
    }

    #[inline]
    fn fast_tanh(x: f32) -> f32 {
        if x > 4.0 { return 1.0; }
        if x < -4.0 { return -1.0; }
        let x2 = x * x;
        x * (27.0 + x2) / (27.0 + 9.0 * x2)
    }

    /// Zero-allocation in-place buffer processing. Uncapped destructive output (NO limiter).
    pub fn process_in_place(&mut self, samples: &mut [f32]) -> f32 {
        let sr = self.sample_rate;
        let mut in_peak = 0.0f32;
        for &s in samples.iter() {
            in_peak = in_peak.max(s.abs());
        }
        self.last_in_peak = in_peak;

        if self.params.muted {
            samples.fill(0.0);
            self.last_out_peak = 0.0;
            return 0.0;
        }
        if !self.params.fx_enabled {
            self.last_out_peak = in_peak;
            return in_peak;
        }

        if (self.params.low_shelf_db - self.last_shelf_db).abs() > 0.1 {
            self.last_shelf_db = self.params.low_shelf_db;
            self.low_shelf.set_low_shelf(sr, 130.0, 0.75, self.params.low_shelf_db.clamp(0.0, 30.0));
        }

        if (self.params.formant_shift - self.last_formant).abs() > 0.1 {
            self.last_formant = self.params.formant_shift;
            let ratio = powf(2.0, self.params.formant_shift.clamp(-12.0, 12.0) / 12.0);
            self.fmt_body.set_peaking(sr, (650.0 * ratio).clamp(180.0, 2600.0), 1.4, if self.params.formant_shift < 0.0 { 6.5 } else { -3.0 });
            self.fmt_air.set_peaking(sr, (2200.0 * ratio).clamp(600.0, 6500.0), 1.2, self.params.formant_shift * 0.7);
        }

        let p = &self.params;
        let gate_thresh = powf(10.0, p.gate_thresh_db.clamp(-80.0, -6.0) / 20.0);
        let gate_atk = 1.0 - expf(-1.0 / (0.002 * sr));
        let gate_rel = 1.0 - expf(-1.0 / (0.080 * sr));

        let d1 = 1.0 + p.hard_drive.clamp(0.0, 100.0) * 0.45;
        let t1 = p.hard_tone.clamp(0.05, 1.0);
        let d2 = 1.0 + p.diode_drive.clamp(0.0, 100.0) * 0.55;
        let t2 = p.diode_tone.clamp(0.05, 1.0);
        let d3 = p.fold_drive.clamp(0.0, 100.0) * 0.14;
        let t3 = p.fold_tone.clamp(0.05, 1.0);

        let bits = p.bit_depth.clamp(1.0, 16.0);
        let levels = powf(2.0, bits) - 1.0;
        let sr_step = (sr / p.sample_rate_hz.clamp(500.0, 48000.0)).max(1.0);

        let rm_inc = 2.0 * core::f64::consts::PI * p.carrier_hz.clamp(20.0, 5000.0) as f64 / sr as f64;
        const COEFF_A: [f32; 4] = [0.6923878, 0.9360654, 0.9882295, 0.9987488];
        const COEFF_B: [f32; 4] = [0.4021921, 0.8561711, 0.9722909, 0.9952885];

        let mb_atk = if p.max_attack_ms <= 0.05 { 1.0 } else { 1.0 - expf(-1.0 / (p.max_attack_ms * 0.001 * sr)) };
        let mb_rel = 1.0 - expf(-1.0 / (0.045 * sr));
        let mb_thresh = powf(10.0, p.max_thresh_db.clamp(-55.0, -3.0) / 20.0);
        let mb_slope = if p.max_ratio >= 80.0 { 1.0 } else { 1.0 - 1.0 / p.max_ratio.clamp(1.0, 100.0) };
        let mb_makeup = powf(10.0, p.max_makeup_db.clamp(0.0, 40.0) / 20.0);

        let pitch_rate = powf(2.0, p.pitch_semitones.clamp(-24.0, 24.0) / 12.0);
        let pitch_delta = 1.0 - pitch_rate;
        const GRAIN_LEN: f32 = 1920.0;

        let delay_samples = (p.delay_ms.clamp(1.0, 50.0) * 0.001 * sr).clamp(1.0, (COMB_BUF_LEN - 2) as f32);
        let comb_fb = p.feedback_pct.clamp(0.0, 95.0) * 0.01;
        let comb_mix = p.comb_mix.clamp(0.0, 1.0);

        let mut peaks = [0.0f32; 10];
        let mut out_peak = 0.0f32;

        for sample in samples.iter_mut() {
            let mut s = *sample;

            // 1. Input Stage
            if !p.input_bypass {
                let y = s - self.dc_x1 + 0.995 * self.dc_y1;
                self.dc_x1 = s;
                self.dc_y1 = y;
                let mut gated = y;
                if p.gate_enabled {
                    let a = y.abs();
                    self.gate_env += (a - self.gate_env) * if a > self.gate_env { gate_atk } else { gate_rel };
                    if self.gate_env < gate_thresh {
                        let r = self.gate_env / gate_thresh.max(1e-6);
                        gated *= r * r;
                    }
                }
                s = gated * p.pre_gain.clamp(1.0, 1000.0);
            }
            peaks[0] = peaks[0].max(s.abs());

            // 2. Multi-stage overdrive
            if !p.overdrive_bypass {
                if p.hard_drive > 0.1 {
                    let dr = s * d1;
                    let cl = dr.clamp(-1.2, 1.2) + dr * 0.12;
                    self.od_lp1 += (cl - self.od_lp1) * t1;
                    s = self.od_lp1;
                }
                if p.diode_drive > 0.1 {
                    let x = s * d2;
                    let asym = if x >= 0.0 { (x * 1.15).min(1.5) } else { -Self::fast_tanh(-x * 0.85) * 0.72 };
                    self.od_lp2 += (asym - self.od_lp2) * t2;
                    s = self.od_lp2;
                }
                if p.fold_drive > 0.1 {
                    let x = s * (1.0 + d3);
                    let f = sinf(x * 1.65) + 0.35 * x;
                    self.od_lp3 += (f - self.od_lp3) * t3;
                    s = self.od_lp3;
                }
            }
            peaks[1] = peaks[1].max(s.abs());

            // 3. Bitcrusher + SR Reducer
            if !p.bitcrush_bypass {
                self.sr_cnt += 1.0;
                if self.sr_cnt >= sr_step {
                    self.sr_cnt -= sr_step;
                    self.held = if bits <= 1.2 {
                        if s >= 0.0 { 1.0 } else { -1.0 }
                    } else {
                        let n = s.clamp(-2.0, 2.0);
                        roundf(n * (levels * 0.5)) / (levels * 0.5)
                    };
                }
                let mix = p.bitcrush_mix.clamp(0.0, 1.0);
                s = s * (1.0 - mix) + self.held * mix;
            }
            peaks[2] = peaks[2].max(s.abs());

            // 4. Ring Mod + Frequency Shifter
            if !p.ringmod_bypass {
                let mut re = s;
                for k in 0..4 {
                    let prev = if k == 0 { self.prev_a } else { self.ap_a[k - 1] };
                    let v = COEFF_A[k] * (re - self.ap_a[k]) + prev;
                    if k == 0 { self.prev_a = s; }
                    self.ap_a[k] = re;
                    re = v;
                }
                let mut im = s;
                for k in 0..4 {
                    let prev = if k == 0 { self.prev_b } else { self.ap_b[k - 1] };
                    let v = COEFF_B[k] * (im - self.ap_b[k]) + prev;
                    if k == 0 { self.prev_b = s; }
                    self.ap_b[k] = im;
                    im = v;
                }
                let c = cos(self.rm_phase) as f32;
                let si = sin(self.rm_phase) as f32;
                self.rm_phase += rm_inc;
                if self.rm_phase >= 2.0 * core::f64::consts::PI {
                    self.rm_phase -= 2.0 * core::f64::consts::PI;
                }
                let rm = p.ring_mix.clamp(0.0, 1.0);
                let sm = p.shift_mix.clamp(0.0, 1.0);
                s = s * (1.0 - rm.max(sm) * 0.7) + (s * c * 1.6) * rm + (re * c - im * si) * sm;
            }
            peaks[3] = peaks[3].max(s.abs());

            // 5. Bass Destroyer
            if !p.bass_bypass {
                let a = s.abs();
                self.bass_env = if a > self.bass_env { self.bass_env + (a - self.bass_env) * 0.08 } else { self.bass_env * 0.996 };
                if self.bass_prev_sign <= 0.0 && s > 0.0 {
                    self.bass_sub_phase = -self.bass_sub_phase;
                }
                self.bass_prev_sign = s;
                let sub = self.sub_lp.process(self.bass_sub_phase * self.bass_env * 2.2);
                let boosted = self.low_shelf.process(s + sub * p.sub_mix.clamp(0.0, 1.5));
                s = (boosted * p.bass_clip_drive.clamp(1.0, 12.0)).clamp(-1.5, 1.5);
            }
            peaks[4] = peaks[4].max(s.abs());

            // 6. 4-Band Maximizer
            if !p.maximizer_bypass {
                let b0 = self.xo_lp[0].process(s);
                let r1 = self.xo_hp[0].process(s);
                let b1 = self.xo_lp[1].process(r1);
                let r2 = self.xo_hp[1].process(r1);
                let b2 = self.xo_lp[2].process(r2);
                let b3 = self.xo_hp[2].process(r2);
                let bands = [b0, b1, b2, b3];
                let mut sum = 0.0f32;
                for bi in 0..4 {
                    let a = bands[bi].abs();
                    self.mb_env[bi] += (a - self.mb_env[bi]) * if a > self.mb_env[bi] { mb_atk } else { mb_rel };
                    let g = if self.mb_env[bi] > mb_thresh {
                        powf(mb_thresh / self.mb_env[bi].max(1e-6), mb_slope)
                    } else {
                        1.0
                    };
                    sum += bands[bi] * g;
                }
                s = sum * mb_makeup;
            }
            peaks[5] = peaks[5].max(s.abs());

            // 7. Pitch + Formant
            if !p.pitch_bypass && (p.pitch_semitones.abs() >= 0.05 || p.formant_shift.abs() >= 0.05) {
                self.pitch_ring[self.pitch_wr] = s;
                let mut out_s = s;
                if p.pitch_semitones.abs() >= 0.05 {
                    self.pitch_ph = (self.pitch_ph + pitch_delta) % GRAIN_LEN;
                    if self.pitch_ph < 0.0 { self.pitch_ph += GRAIN_LEN; }
                    let ph2 = (self.pitch_ph + GRAIN_LEN * 0.5) % GRAIN_LEN;
                    let g1 = 0.5 * (1.0 - cosf(2.0 * core::f32::consts::PI * self.pitch_ph / GRAIN_LEN));
                    let g2 = 0.5 * (1.0 - cosf(2.0 * core::f32::consts::PI * ph2 / GRAIN_LEN));
                    out_s = read_ring(&self.pitch_ring, self.pitch_wr as f32 - self.pitch_ph) * g1
                        + read_ring(&self.pitch_ring, self.pitch_wr as f32 - ph2) * g2;
                }
                if p.formant_shift.abs() >= 0.05 {
                    out_s = self.fmt_air.process(self.fmt_body.process(out_s));
                }
                self.pitch_wr = (self.pitch_wr + 1) & (PITCH_BUF_LEN - 1);
                s = out_s;
            }
            peaks[6] = peaks[6].max(s.abs());

            // 8. Comb Delay
            if !p.comb_bypass {
                let mut rp = self.comb_wr as f32 - delay_samples;
                if rp < 0.0 { rp += COMB_BUF_LEN as f32; }
                let i0 = (rp as usize) % COMB_BUF_LEN;
                let i1 = (i0 + 1) % COMB_BUF_LEN;
                let frac = rp - floorf(rp);
                let delayed = self.comb_buf[i0] * (1.0 - frac) + self.comb_buf[i1] * frac;
                let next = (s + delayed * comb_fb).clamp(-8.0, 8.0);
                self.comb_buf[self.comb_wr] = if next.is_finite() { next } else { 0.0 };
                self.comb_wr = (self.comb_wr + 1) % COMB_BUF_LEN;
                s = s * (1.0 - comb_mix * 0.5) + delayed * comb_mix;
            }
            peaks[7] = peaks[7].max(s.abs());

            // 9. Noise Layer
            if !p.noise_bypass && p.noise_level > 0.001 {
                let a = s.abs();
                self.noise_env = if a > self.noise_env { self.noise_env + (a - self.noise_env) * 0.1 } else { self.noise_env * 0.992 };
                self.rng ^= self.rng << 13;
                self.rng ^= self.rng >> 17;
                self.rng ^= self.rng << 5;
                let white = ((self.rng & 0xFFFF) as f32 / 32768.0) - 1.0;
                self.b0 = 0.997 * self.b0 + white * 0.029;
                self.b1 = 0.985 * self.b1 + white * 0.032;
                self.b2 = 0.950 * self.b2 + white * 0.048;
                let pink = (self.b0 + self.b1 + self.b2 + white * 0.18) * 2.5;
                let pb = p.pink_balance.clamp(0.0, 1.0);
                let gate = if p.noise_voice_gated { ((self.noise_env - 0.012) * 14.0).clamp(0.0, 1.0) } else { 1.0 };
                s += (white * (1.0 - pb) + pink * pb) * p.noise_level.clamp(0.0, 1.5) * gate;
            }
            peaks[8] = peaks[8].max(s.abs());

            // 10. Punch Clip + Uncapped Post Gain (NO limiter, NO safety ceiling)
            if !p.punch_bypass {
                let th = p.punch_thresh.clamp(0.1, 1.0);
                s = s.clamp(-th, th) * p.punch_post_gain.clamp(1.0, 10.0);
            }
            peaks[9] = peaks[9].max(s.abs());

            if !s.is_finite() { s = 0.0; }
            *sample = s;
            out_peak = out_peak.max(s.abs());
        }

        for i in 0..10 {
            self.stage_peaks[i] = if peaks[i] >= self.stage_peaks[i] {
                peaks[i]
            } else {
                self.stage_peaks[i] * 0.85 + peaks[i] * 0.15
            };
        }
        self.last_out_peak = out_peak;
        out_peak
    }
}

#[inline]
fn read_ring(ring: &[f32], mut pos: f32) -> f32 {
    let len = PITCH_BUF_LEN as f32;
    while pos < 0.0 { pos += len; }
    let i0 = (pos as usize) & (PITCH_BUF_LEN - 1);
    let i1 = (i0 + 1) & (PITCH_BUF_LEN - 1);
    let frac = pos - floorf(pos);
    ring[i0] * (1.0 - frac) + ring[i1] * frac
}

// ---------- Zero-Dependency C/WASM ABI for AudioWorklet ----------
#[no_mangle]
pub extern "C" fn dsp_new(sample_rate: f32) -> *mut McBoysRack {
    Box::into_raw(McBoysRack::new_boxed(sample_rate))
}

#[no_mangle]
pub unsafe extern "C" fn dsp_free(ptr: *mut McBoysRack) {
    if !ptr.is_null() {
        drop(Box::from_raw(ptr));
    }
}

#[no_mangle]
pub extern "C" fn dsp_alloc(len_f32: usize) -> *mut f32 {
    #[cfg(all(not(feature = "std"), target_arch = "wasm32"))]
    unsafe {
        let p = wasm_alloc::static_io_ptr(len_f32.max(1));
        if !p.is_null() {
            return p;
        }
    }
    let mut v = alloc::vec![0.0f32; len_f32.max(1)];
    let ptr = v.as_mut_ptr();
    core::mem::forget(v);
    ptr
}

#[no_mangle]
pub unsafe extern "C" fn dsp_process(ptr: *mut McBoysRack, buf: *mut f32, len: usize) -> f32 {
    if ptr.is_null() || buf.is_null() || len == 0 {
        return 0.0;
    }
    let rack = &mut *ptr;
    let slice = core::slice::from_raw_parts_mut(buf, len);
    rack.process_in_place(slice)
}

#[no_mangle]
pub unsafe extern "C" fn dsp_set_badness(ptr: *mut McBoysRack, val: f32) {
    if !ptr.is_null() {
        (&mut *ptr).params.apply_badness(val);
    }
}

#[no_mangle]
pub unsafe extern "C" fn dsp_apply_preset(ptr: *mut McBoysRack, id: u32) {
    if !ptr.is_null() {
        let rack = &mut *ptr;
        let keep_fx = rack.params.fx_enabled;
        let keep_mute = rack.params.muted;
        rack.params = RackParams::preset(id);
        rack.params.fx_enabled = keep_fx;
        rack.params.muted = keep_mute;
    }
}

#[no_mangle]
pub unsafe extern "C" fn dsp_set_param(ptr: *mut McBoysRack, key: u32, val: f32) {
    if !ptr.is_null() {
        (&mut *ptr).params.set_param_by_id(key, val);
    }
}

#[no_mangle]
pub unsafe extern "C" fn dsp_last_in_peak(ptr: *mut McBoysRack) -> f32 {
    if ptr.is_null() { 0.0 } else { (&*ptr).last_in_peak }
}

#[no_mangle]
pub unsafe extern "C" fn dsp_last_peak(ptr: *mut McBoysRack) -> f32 {
    if ptr.is_null() { 0.0 } else { (&*ptr).last_out_peak }
}

#[no_mangle]
pub unsafe extern "C" fn dsp_reset(ptr: *mut McBoysRack) {
    if !ptr.is_null() {
        (&mut *ptr).reset();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use alloc::vec::Vec;
    #[cfg(feature = "std")]
    use params::{ParamKind, PARAM_TABLE};

    fn gen_test_signal(len: usize, sr: f32) -> Vec<f32> {
        let mut rng: u32 = 0xDEAD_BEEF;
        (0..len)
            .map(|i| {
                rng ^= rng << 13;
                rng ^= rng >> 17;
                rng ^= rng << 5;
                let noise = ((rng & 0xFFFF) as f32 / 32768.0 - 1.0) * 0.05;
                let sine = sinf(2.0 * core::f32::consts::PI * 1000.0 * (i as f32) / sr) * 0.25;
                sine + noise
            })
            .collect()
    }

    fn rms_and_peak(buf: &[f32]) -> (f32, f32) {
        let mut sum = 0.0f64;
        let mut peak = 0.0f32;
        for &s in buf {
            sum += (s as f64) * (s as f64);
            peak = peak.max(s.abs());
        }
        ((sum / buf.len().max(1) as f64).sqrt() as f32, peak)
    }

    #[cfg(feature = "std")]
    #[test]
    fn param_table_covers_every_rack_field() {
        let val = serde_json::to_value(RackParams::default()).unwrap();
        let obj = val.as_object().unwrap();
        assert_eq!(obj.len(), PARAM_TABLE.len(), "PARAM_TABLE length mismatch");
        let mut p = RackParams::default();
        for desc in PARAM_TABLE {
            assert!(obj.contains_key(desc.field), "Field {} missing in RackParams JSON", desc.field);
            let test_v = match desc.kind {
                ParamKind::Bool => 1.0,
                ParamKind::Float => 42.5,
            };
            p.set_param_by_id(desc.id, test_v);
            assert_eq!(p.get_param_by_id(desc.id), Some(test_v), "Roundtrip failed for {}", desc.field);
            if desc.kind == ParamKind::Bool {
                p.set_param_by_id(desc.id, 0.0);
                assert_eq!(p.get_param_by_id(desc.id), Some(0.0), "Bool zero failed for {}", desc.field);
            }
        }
    }

    #[test]
    fn golden_presets_uncapped_and_deterministic() {
        for (idx, min_peak) in [(0u32, 2.0f32), (1u32, 3.0f32), (5u32, 8.0f32)] {
            let mut a = McBoysRack::new_boxed(48000.0);
            let mut b = McBoysRack::new_boxed(48000.0);
            a.params = RackParams::preset(idx);
            b.params = RackParams::preset(idx);
            let mut buf_a = gen_test_signal(4096, 48000.0);
            let mut buf_b = buf_a.clone();
            a.process_in_place(&mut buf_a);
            b.process_in_place(&mut buf_b);
            let (rms_a, pk_a) = rms_and_peak(&buf_a);
            let (rms_b, pk_b) = rms_and_peak(&buf_b);
            assert!((rms_a - rms_b).abs() < 1e-5);
            assert!((pk_a - pk_b).abs() < 1e-5);
            assert!(pk_a >= min_peak, "Preset {idx} peak {pk_a} < {min_peak}");
        }
        assert!(core::mem::size_of::<McBoysRack>() <= 1024, "size={}", core::mem::size_of::<McBoysRack>());
    }

    #[test]
    fn wasm_abi_free_and_reuse_works() {
        unsafe {
            for i in 0..8 {
                let ptr = dsp_new(48000.0);
                assert!(!ptr.is_null());
                dsp_apply_preset(ptr, i % 6);
                let mut pk = 0.0f32;
                let full = gen_test_signal(2048, 48000.0);
                for chunk in full.chunks_exact(128) {
                    let mut block = chunk.to_vec();
                    pk = dsp_process(ptr, block.as_mut_ptr(), block.len());
                }
                assert!(pk > 0.1 && pk.is_finite(), "Preset {} failed pk={}", i % 6, pk);
                dsp_free(ptr);
            }
        }
    }

    #[test]
    fn ten_second_presets_48k_and_44k_are_finite_and_bypass_is_bit_exact() {
        for sr in [48_000.0f32, 44_100.0f32] {
            let n = (sr as usize) * 10;
            let mut rng: u32 = 0x1234_5678;
            let mut src = Vec::with_capacity(n);
            for i in 0..n {
                rng ^= rng << 13;
                rng ^= rng >> 17;
                rng ^= rng << 5;
                let w = ((rng & 0xFFFF) as f32 / 32768.0 - 1.0) * 0.25;
                // Alternating speech-like bursts and silence windows
                let burst = if (i / (sr as usize / 2)) % 2 == 0 { 1.0 } else { 0.0 };
                src.push(w * burst);
            }

            // Bit-exact passthrough when fx_enabled = false
            let mut bypass_rack = McBoysRack::new_boxed(sr);
            bypass_rack.params.fx_enabled = false;
            let mut bypass_buf = src.clone();
            bypass_rack.process_in_place(&mut bypass_buf);
            assert_eq!(bypass_buf, src, "fx_enabled=false must be bit-exact passthrough at {sr}Hz");

            // All 6 presets over 10s of noise + silence bursts
            for preset in 0..=5 {
                let mut rack = McBoysRack::new_boxed(sr);
                rack.params = RackParams::preset(preset);
                let mut buf = src.clone();
                for block in buf.chunks_mut(128) {
                    rack.process_in_place(block);
                }
                for (idx, &s) in buf.iter().enumerate() {
                    assert!(s.is_finite(), "Non-finite sample at sr={sr}, preset={preset}, idx={idx}: {s}");
                }
                let (rms, peak) = rms_and_peak(&buf);
                assert!(rms > 0.05 && peak > 0.5, "Preset {preset} at {sr}Hz too quiet: rms={rms} peak={peak}");
            }
        }
    }

    #[test]
    fn pink_noise_minus_20dbfs_loudness_presets() {
        // Deterministic Paul Kellet pink noise scaled to -20 dBFS (RMS = 0.1)
        let n = 48_000usize;
        let mut rng: u32 = 0xCAFE_BABE;
        let (mut b0, mut b1, mut b2, mut b3, mut b4, mut b5, mut b6) = (0.0f32, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0);
        let mut raw = Vec::with_capacity(n);
        for _ in 0..n {
            rng ^= rng << 13;
            rng ^= rng >> 17;
            rng ^= rng << 5;
            let white = (rng as f32 / u32::MAX as f32) * 2.0 - 1.0;
            b0 = 0.99886 * b0 + white * 0.0555179;
            b1 = 0.99332 * b1 + white * 0.0750759;
            b2 = 0.96900 * b2 + white * 0.1538520;
            b3 = 0.86650 * b3 + white * 0.3104856;
            b4 = 0.55000 * b4 + white * 0.5329522;
            b5 = -0.7616 * b5 - white * 0.0168980;
            let pink = b0 + b1 + b2 + b3 + b4 + b5 + b6 + white * 0.5362;
            b6 = white * 0.115926;
            raw.push(pink * 0.11);
        }
        let (raw_rms, _) = rms_and_peak(&raw);
        let scale = 0.1f32 / raw_rms.max(1e-6);
        for s in &mut raw {
            *s *= scale;
        }
        for preset in 0..=5 {
            let mut rack = McBoysRack::new_boxed(48_000.0);
            rack.params = RackParams::preset(preset);
            let mut buf = raw.clone();
            for block in buf.chunks_mut(128) {
                rack.process_in_place(block);
            }
            let (out_rms, out_peak) = rms_and_peak(&buf);
            assert!(out_rms.is_finite() && out_peak.is_finite());
            assert!(out_rms > 0.25, "Preset {preset} pink RMS {out_rms} did not amplify -20 dBFS input");
        }
    }
}
