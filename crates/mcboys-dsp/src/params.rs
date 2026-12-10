use libm::powf;

#[cfg(feature = "std")]
use serde::{Deserialize, Serialize};

pub const PRESET_NAMES: [&str; 6] = [
    "Loud",
    "Destroyed",
    "Demon",
    "Robot Scream",
    "Bass Nuke",
    "Total Annihilation",
];

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ParamKind {
    Bool,
    Float,
}

#[derive(Clone, Copy, Debug)]
pub struct ParamDesc {
    pub id: u32,
    pub field: &'static str,
    pub kind: ParamKind,
}

pub const PARAM_TABLE: &[ParamDesc] = &[
    ParamDesc { id: 0, field: "fx_enabled", kind: ParamKind::Bool },
    ParamDesc { id: 1, field: "muted", kind: ParamKind::Bool },
    ParamDesc { id: 2, field: "badness", kind: ParamKind::Float },

    ParamDesc { id: 10, field: "input_bypass", kind: ParamKind::Bool },
    ParamDesc { id: 11, field: "pre_gain", kind: ParamKind::Float },
    ParamDesc { id: 12, field: "gate_enabled", kind: ParamKind::Bool },
    ParamDesc { id: 13, field: "gate_thresh_db", kind: ParamKind::Float },

    ParamDesc { id: 20, field: "overdrive_bypass", kind: ParamKind::Bool },
    ParamDesc { id: 21, field: "hard_drive", kind: ParamKind::Float },
    ParamDesc { id: 22, field: "hard_tone", kind: ParamKind::Float },
    ParamDesc { id: 23, field: "diode_drive", kind: ParamKind::Float },
    ParamDesc { id: 24, field: "diode_tone", kind: ParamKind::Float },
    ParamDesc { id: 25, field: "fold_drive", kind: ParamKind::Float },
    ParamDesc { id: 26, field: "fold_tone", kind: ParamKind::Float },

    ParamDesc { id: 30, field: "bitcrush_bypass", kind: ParamKind::Bool },
    ParamDesc { id: 31, field: "bit_depth", kind: ParamKind::Float },
    ParamDesc { id: 32, field: "sample_rate_hz", kind: ParamKind::Float },
    ParamDesc { id: 33, field: "bitcrush_mix", kind: ParamKind::Float },

    ParamDesc { id: 40, field: "ringmod_bypass", kind: ParamKind::Bool },
    ParamDesc { id: 41, field: "carrier_hz", kind: ParamKind::Float },
    ParamDesc { id: 42, field: "ring_mix", kind: ParamKind::Float },
    ParamDesc { id: 43, field: "shift_mix", kind: ParamKind::Float },

    ParamDesc { id: 50, field: "bass_bypass", kind: ParamKind::Bool },
    ParamDesc { id: 51, field: "sub_mix", kind: ParamKind::Float },
    ParamDesc { id: 52, field: "low_shelf_db", kind: ParamKind::Float },
    ParamDesc { id: 53, field: "bass_clip_drive", kind: ParamKind::Float },

    ParamDesc { id: 60, field: "maximizer_bypass", kind: ParamKind::Bool },
    ParamDesc { id: 61, field: "max_ratio", kind: ParamKind::Float },
    ParamDesc { id: 62, field: "max_attack_ms", kind: ParamKind::Float },
    ParamDesc { id: 63, field: "max_thresh_db", kind: ParamKind::Float },
    ParamDesc { id: 64, field: "max_makeup_db", kind: ParamKind::Float },

    ParamDesc { id: 70, field: "pitch_bypass", kind: ParamKind::Bool },
    ParamDesc { id: 71, field: "pitch_semitones", kind: ParamKind::Float },
    ParamDesc { id: 72, field: "formant_shift", kind: ParamKind::Float },

    ParamDesc { id: 80, field: "comb_bypass", kind: ParamKind::Bool },
    ParamDesc { id: 81, field: "delay_ms", kind: ParamKind::Float },
    ParamDesc { id: 82, field: "feedback_pct", kind: ParamKind::Float },
    ParamDesc { id: 83, field: "comb_mix", kind: ParamKind::Float },

    ParamDesc { id: 90, field: "noise_bypass", kind: ParamKind::Bool },
    ParamDesc { id: 91, field: "noise_level", kind: ParamKind::Float },
    ParamDesc { id: 92, field: "pink_balance", kind: ParamKind::Float },
    ParamDesc { id: 93, field: "noise_voice_gated", kind: ParamKind::Bool },

    ParamDesc { id: 100, field: "punch_bypass", kind: ParamKind::Bool },
    ParamDesc { id: 101, field: "punch_thresh", kind: ParamKind::Float },
    ParamDesc { id: 102, field: "punch_post_gain", kind: ParamKind::Float },
];

#[derive(Clone, Debug, PartialEq)]
#[cfg_attr(feature = "std", derive(Serialize, Deserialize))]
#[repr(C)]
pub struct RackParams {
    pub fx_enabled: bool,
    pub muted: bool,
    pub badness: f32,

    // 1. Input stage (1-1000x, DC, gate)
    pub input_bypass: bool,
    pub pre_gain: f32,
    pub gate_enabled: bool,
    pub gate_thresh_db: f32,

    // 2. Multi-stage overdrive
    pub overdrive_bypass: bool,
    pub hard_drive: f32,
    pub hard_tone: f32,
    pub diode_drive: f32,
    pub diode_tone: f32,
    pub fold_drive: f32,
    pub fold_tone: f32,

    // 3. Bitcrusher + SR reducer
    pub bitcrush_bypass: bool,
    pub bit_depth: f32,
    pub sample_rate_hz: f32,
    pub bitcrush_mix: f32,

    // 4. Ring mod + freq shifter
    pub ringmod_bypass: bool,
    pub carrier_hz: f32,
    pub ring_mix: f32,
    pub shift_mix: f32,

    // 5. Bass destroyer
    pub bass_bypass: bool,
    pub sub_mix: f32,
    pub low_shelf_db: f32,
    pub bass_clip_drive: f32,

    // 6. 4-band maximizer
    pub maximizer_bypass: bool,
    pub max_ratio: f32,
    pub max_attack_ms: f32,
    pub max_thresh_db: f32,
    pub max_makeup_db: f32,

    // 7. Pitch + formant shift
    pub pitch_bypass: bool,
    pub pitch_semitones: f32,
    pub formant_shift: f32,

    // 8. Feedback delay / comb filter
    pub comb_bypass: bool,
    pub delay_ms: f32,
    pub feedback_pct: f32,
    pub comb_mix: f32,

    // 9. Noise layer
    pub noise_bypass: bool,
    pub noise_level: f32,
    pub pink_balance: f32,
    pub noise_voice_gated: bool,

    // 10. Punch clip + post-gain past full scale
    pub punch_bypass: bool,
    pub punch_thresh: f32,
    pub punch_post_gain: f32,
}

impl Default for RackParams {
    fn default() -> Self {
        Self::preset(1) // Destroyed default
    }
}

impl RackParams {
    pub fn set_param_by_id(&mut self, key: u32, val: f32) {
        match key {
            0 => self.fx_enabled = val >= 0.5,
            1 => self.muted = val >= 0.5,
            2 => self.badness = val,
            10 => self.input_bypass = val >= 0.5,
            11 => self.pre_gain = val,
            12 => self.gate_enabled = val >= 0.5,
            13 => self.gate_thresh_db = val,
            20 => self.overdrive_bypass = val >= 0.5,
            21 => self.hard_drive = val,
            22 => self.hard_tone = val,
            23 => self.diode_drive = val,
            24 => self.diode_tone = val,
            25 => self.fold_drive = val,
            26 => self.fold_tone = val,
            30 => self.bitcrush_bypass = val >= 0.5,
            31 => self.bit_depth = val,
            32 => self.sample_rate_hz = val,
            33 => self.bitcrush_mix = val,
            40 => self.ringmod_bypass = val >= 0.5,
            41 => self.carrier_hz = val,
            42 => self.ring_mix = val,
            43 => self.shift_mix = val,
            50 => self.bass_bypass = val >= 0.5,
            51 => self.sub_mix = val,
            52 => self.low_shelf_db = val,
            53 => self.bass_clip_drive = val,
            60 => self.maximizer_bypass = val >= 0.5,
            61 => self.max_ratio = val,
            62 => self.max_attack_ms = val,
            63 => self.max_thresh_db = val,
            64 => self.max_makeup_db = val,
            70 => self.pitch_bypass = val >= 0.5,
            71 => self.pitch_semitones = val,
            72 => self.formant_shift = val,
            80 => self.comb_bypass = val >= 0.5,
            81 => self.delay_ms = val,
            82 => self.feedback_pct = val,
            83 => self.comb_mix = val,
            90 => self.noise_bypass = val >= 0.5,
            91 => self.noise_level = val,
            92 => self.pink_balance = val,
            93 => self.noise_voice_gated = val >= 0.5,
            100 => self.punch_bypass = val >= 0.5,
            101 => self.punch_thresh = val,
            102 => self.punch_post_gain = val,
            _ => {}
        }
    }

    pub fn get_param_by_id(&self, key: u32) -> Option<f32> {
        Some(match key {
            0 => if self.fx_enabled { 1.0 } else { 0.0 },
            1 => if self.muted { 1.0 } else { 0.0 },
            2 => self.badness,
            10 => if self.input_bypass { 1.0 } else { 0.0 },
            11 => self.pre_gain,
            12 => if self.gate_enabled { 1.0 } else { 0.0 },
            13 => self.gate_thresh_db,
            20 => if self.overdrive_bypass { 1.0 } else { 0.0 },
            21 => self.hard_drive,
            22 => self.hard_tone,
            23 => self.diode_drive,
            24 => self.diode_tone,
            25 => self.fold_drive,
            26 => self.fold_tone,
            30 => if self.bitcrush_bypass { 1.0 } else { 0.0 },
            31 => self.bit_depth,
            32 => self.sample_rate_hz,
            33 => self.bitcrush_mix,
            40 => if self.ringmod_bypass { 1.0 } else { 0.0 },
            41 => self.carrier_hz,
            42 => self.ring_mix,
            43 => self.shift_mix,
            50 => if self.bass_bypass { 1.0 } else { 0.0 },
            51 => self.sub_mix,
            52 => self.low_shelf_db,
            53 => self.bass_clip_drive,
            60 => if self.maximizer_bypass { 1.0 } else { 0.0 },
            61 => self.max_ratio,
            62 => self.max_attack_ms,
            63 => self.max_thresh_db,
            64 => self.max_makeup_db,
            70 => if self.pitch_bypass { 1.0 } else { 0.0 },
            71 => self.pitch_semitones,
            72 => self.formant_shift,
            80 => if self.comb_bypass { 1.0 } else { 0.0 },
            81 => self.delay_ms,
            82 => self.feedback_pct,
            83 => self.comb_mix,
            90 => if self.noise_bypass { 1.0 } else { 0.0 },
            91 => self.noise_level,
            92 => self.pink_balance,
            93 => if self.noise_voice_gated { 1.0 } else { 0.0 },
            100 => if self.punch_bypass { 1.0 } else { 0.0 },
            101 => self.punch_thresh,
            102 => self.punch_post_gain,
            _ => return None,
        })
    }

    /// Curated Badness (0..100) scaling from clean boost -> TOTAL ANNIHILATION
    pub fn apply_badness(&mut self, badness: f32) {
        let b = badness.clamp(0.0, 100.0);
        let u = b * 0.01;
        let sq = u * u;
        self.badness = b;

        self.pre_gain = 1.0 + 999.0 * powf(u, 2.8);
        self.hard_drive = (u * 100.0).min(100.0);
        self.diode_drive = (sq * 100.0).min(100.0);
        self.fold_drive = ((u - 0.15).max(0.0) / 0.85 * 100.0).min(100.0);
        self.hard_tone = 0.85;
        self.diode_tone = 0.78;
        self.fold_tone = 0.85;

        self.bitcrush_bypass = b < 15.0;
        self.bit_depth = 16.0 - 15.0 * powf(u, 1.15);
        self.sample_rate_hz = 48000.0 - 47500.0 * powf(u, 0.7);
        self.bitcrush_mix = ((u - 0.15).max(0.0) / 0.85).min(1.0);

        self.ringmod_bypass = b < 42.0;
        self.carrier_hz = 120.0 + 1700.0 * sq;
        self.ring_mix = ((u - 0.42).max(0.0) / 0.58 * 0.95).min(1.0);
        self.shift_mix = ((u - 0.50).max(0.0) / 0.50 * 0.85).min(1.0);

        self.bass_bypass = b < 22.0;
        self.sub_mix = 1.5 * sq;
        self.low_shelf_db = 30.0 * u;
        self.bass_clip_drive = 1.0 + 11.0 * sq;

        self.maximizer_bypass = false;
        self.max_ratio = 4.0 + 96.0 * u;
        self.max_attack_ms = (1.0 - u) * 3.0;
        self.max_thresh_db = -18.0 - 37.0 * u;
        self.max_makeup_db = 10.0 + 30.0 * u;

        self.pitch_bypass = b < 65.0;
        if b >= 65.0 {
            self.pitch_semitones = -12.0 * ((b - 65.0) / 35.0).clamp(0.0, 1.0);
            self.formant_shift = -8.0 * ((b - 65.0) / 35.0).clamp(0.0, 1.0);
        } else {
            self.pitch_semitones = 0.0;
            self.formant_shift = 0.0;
        }

        self.comb_bypass = b < 55.0;
        self.delay_ms = 5.0 + 12.0 * (1.0 - u);
        self.feedback_pct = 95.0 * sq;
        self.comb_mix = ((u - 0.55).max(0.0) / 0.45).min(1.0);

        self.noise_bypass = b < 48.0;
        self.noise_level = 1.2 * powf((u - 0.45).max(0.0) / 0.55, 1.4);
        self.noise_voice_gated = b < 90.0;

        self.punch_bypass = false;
        self.punch_thresh = 1.0 - 0.15 * (u * (1.0 - u) * 4.0);
        self.punch_post_gain = 1.0 + 9.0 * sq;
    }

    /// 0=Loud, 1=Destroyed, 2=Demon, 3=Robot Scream, 4=Bass Nuke, 5=Total Annihilation
    /// Values aligned 1:1 with PC WPF `RackPreset.BuiltInPresets` (`AudioPreset.cs`).
    pub fn preset(id: u32) -> Self {
        let mut p = Self {
            fx_enabled: true,
            muted: false,
            badness: 32.0,
            input_bypass: false,
            pre_gain: 14.0,
            gate_enabled: false,
            gate_thresh_db: -48.0,

            overdrive_bypass: false,
            hard_drive: 35.0,
            hard_tone: 0.85,
            diode_drive: 30.0,
            diode_tone: 0.8,
            fold_drive: 10.0,
            fold_tone: 0.85,

            bitcrush_bypass: true,
            bit_depth: 8.0,
            sample_rate_hz: 12000.0,
            bitcrush_mix: 0.8,

            ringmod_bypass: true,
            carrier_hz: 240.0,
            ring_mix: 0.65,
            shift_mix: 0.45,

            bass_bypass: true,
            sub_mix: 0.75,
            low_shelf_db: 18.0,
            bass_clip_drive: 3.0,

            maximizer_bypass: false,
            max_ratio: 30.0,
            max_attack_ms: 0.0,
            max_thresh_db: -26.0,
            max_makeup_db: 22.0,

            pitch_bypass: true,
            pitch_semitones: 0.0,
            formant_shift: 0.0,

            comb_bypass: true,
            delay_ms: 9.0,
            feedback_pct: 65.0,
            comb_mix: 0.5,

            noise_bypass: true,
            noise_level: 0.25,
            pink_balance: 0.4,
            noise_voice_gated: true,

            punch_bypass: false,
            punch_thresh: 1.0,
            punch_post_gain: 2.5,
        };

        match id {
            0 => {} // Loud
            1 => {
                // Destroyed (PC parity)
                p.badness = 78.0;
                p.pre_gain = 65.0;
                p.hard_drive = 88.0;
                p.hard_tone = 0.72;
                p.diode_drive = 82.0;
                p.diode_tone = 0.7;
                p.fold_drive = 65.0;
                p.fold_tone = 0.8;
                p.bitcrush_bypass = false;
                p.bit_depth = 5.0;
                p.sample_rate_hz = 7500.0;
                p.bitcrush_mix = 0.85;
                p.max_ratio = 100.0;
                p.max_attack_ms = 0.0;
                p.max_thresh_db = -34.0;
                p.max_makeup_db = 30.0;
                p.noise_bypass = false;
                p.noise_level = 0.35;
                p.pink_balance = 0.25;
                p.noise_voice_gated = true;
                p.punch_thresh = 0.9;
                p.punch_post_gain = 4.5;
            }
            2 => {
                // Demon (PC parity)
                p.badness = 82.0;
                p.pre_gain = 48.0;
                p.hard_drive = 75.0;
                p.hard_tone = 0.5;
                p.diode_drive = 78.0;
                p.diode_tone = 0.45;
                p.fold_drive = 55.0;
                p.fold_tone = 0.55;
                p.bass_bypass = false;
                p.sub_mix = 1.15;
                p.low_shelf_db = 24.0;
                p.bass_clip_drive = 5.0;
                p.max_ratio = 90.0;
                p.max_attack_ms = 0.0;
                p.max_thresh_db = -32.0;
                p.max_makeup_db = 26.0;
                p.pitch_bypass = false;
                p.pitch_semitones = -12.0;
                p.formant_shift = -7.0;
                p.comb_bypass = false;
                p.delay_ms = 14.0;
                p.feedback_pct = 55.0;
                p.comb_mix = 0.38;
                p.punch_thresh = 1.0;
                p.punch_post_gain = 4.0;
            }
            3 => {
                // Robot Scream (PC parity)
                p.badness = 85.0;
                p.pre_gain = 70.0;
                p.hard_drive = 82.0;
                p.hard_tone = 0.9;
                p.diode_drive = 75.0;
                p.diode_tone = 0.85;
                p.fold_drive = 70.0;
                p.fold_tone = 0.9;
                p.bitcrush_bypass = false;
                p.bit_depth = 4.0;
                p.sample_rate_hz = 5200.0;
                p.bitcrush_mix = 0.9;
                p.ringmod_bypass = false;
                p.carrier_hz = 420.0;
                p.ring_mix = 0.85;
                p.shift_mix = 0.75;
                p.max_ratio = 100.0;
                p.max_attack_ms = 0.0;
                p.max_thresh_db = -35.0;
                p.max_makeup_db = 32.0;
                p.comb_bypass = false;
                p.delay_ms = 4.5;
                p.feedback_pct = 88.0;
                p.comb_mix = 0.7;
                p.punch_thresh = 0.85;
                p.punch_post_gain = 5.0;
            }
            4 => {
                // Bass Nuke (PC parity)
                p.badness = 90.0;
                p.pre_gain = 95.0;
                p.hard_drive = 90.0;
                p.hard_tone = 0.38;
                p.diode_drive = 85.0;
                p.diode_tone = 0.35;
                p.fold_drive = 50.0;
                p.fold_tone = 0.45;
                p.bass_bypass = false;
                p.sub_mix = 1.5;
                p.low_shelf_db = 30.0;
                p.bass_clip_drive = 10.0;
                p.max_ratio = 100.0;
                p.max_attack_ms = 0.0;
                p.max_thresh_db = -38.0;
                p.max_makeup_db = 36.0;
                p.pitch_bypass = false;
                p.pitch_semitones = -5.0;
                p.formant_shift = -4.0;
                p.punch_thresh = 0.95;
                p.punch_post_gain = 6.5;
            }
            _ => {
                // Total Annihilation (PC parity)
                p.badness = 100.0;
                p.pre_gain = 1000.0;
                p.gate_enabled = false;
                p.hard_drive = 100.0;
                p.hard_tone = 1.0;
                p.diode_drive = 100.0;
                p.diode_tone = 1.0;
                p.fold_drive = 100.0;
                p.fold_tone = 1.0;
                p.bitcrush_bypass = false;
                p.bit_depth = 1.0;
                p.sample_rate_hz = 500.0;
                p.bitcrush_mix = 1.0;
                p.ringmod_bypass = false;
                p.carrier_hz = 1850.0;
                p.ring_mix = 1.0;
                p.shift_mix = 1.0;
                p.bass_bypass = false;
                p.sub_mix = 1.5;
                p.low_shelf_db = 30.0;
                p.bass_clip_drive = 12.0;
                p.max_ratio = 100.0;
                p.max_attack_ms = 0.0;
                p.max_thresh_db = -55.0;
                p.max_makeup_db = 40.0;
                p.pitch_bypass = false;
                p.pitch_semitones = -12.0;
                p.formant_shift = -12.0;
                p.comb_bypass = false;
                p.delay_ms = 6.0;
                p.feedback_pct = 95.0;
                p.comb_mix = 1.0;
                p.noise_bypass = false;
                p.noise_level = 1.5;
                p.pink_balance = 0.2;
                p.noise_voice_gated = false;
                p.punch_thresh = 1.0;
                p.punch_post_gain = 10.0;
            }
        }
        p
    }
}
