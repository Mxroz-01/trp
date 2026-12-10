use libm::{cosf, powf, sinf, sqrtf};

#[derive(Clone, Copy, Default)]
pub struct Biquad {
    b0: f32,
    b1: f32,
    b2: f32,
    a1: f32,
    a2: f32,
    z1: f32,
    z2: f32,
}

impl Biquad {
    pub const fn identity() -> Self {
        Self { b0: 1.0, b1: 0.0, b2: 0.0, a1: 0.0, a2: 0.0, z1: 0.0, z2: 0.0 }
    }

    pub fn reset(&mut self) {
        self.z1 = 0.0;
        self.z2 = 0.0;
    }

    pub fn set_bypass(&mut self) {
        self.b0 = 1.0;
        self.b1 = 0.0;
        self.b2 = 0.0;
        self.a1 = 0.0;
        self.a2 = 0.0;
    }

    pub fn set_low_pass(&mut self, sr: f32, freq: f32, q: f32) {
        let f = freq.clamp(20.0, sr * 0.45);
        let w0 = 2.0 * core::f32::consts::PI * f / sr;
        let cos_w0 = cosf(w0);
        let alpha = sinf(w0) / (2.0 * q.max(0.2));
        let b0 = (1.0 - cos_w0) * 0.5;
        let b1 = 1.0 - cos_w0;
        self.set_coeffs(b0, b1, b0, 1.0 + alpha, -2.0 * cos_w0, 1.0 - alpha);
    }

    pub fn set_high_pass(&mut self, sr: f32, freq: f32, q: f32) {
        let f = freq.clamp(20.0, sr * 0.45);
        let w0 = 2.0 * core::f32::consts::PI * f / sr;
        let cos_w0 = cosf(w0);
        let alpha = sinf(w0) / (2.0 * q.max(0.2));
        let b0 = (1.0 + cos_w0) * 0.5;
        let b1 = -(1.0 + cos_w0);
        self.set_coeffs(b0, b1, b0, 1.0 + alpha, -2.0 * cos_w0, 1.0 - alpha);
    }

    pub fn set_low_shelf(&mut self, sr: f32, freq: f32, slope: f32, db_gain: f32) {
        if db_gain.abs() < 0.01 {
            self.set_bypass();
            return;
        }
        let a = powf(10.0, db_gain / 40.0);
        let f = freq.clamp(20.0, sr * 0.45);
        let w0 = 2.0 * core::f32::consts::PI * f / sr;
        let cos_w0 = cosf(w0);
        let sin_w0 = sinf(w0);
        let alpha = sin_w0 * 0.5 * sqrtf(((a + 1.0 / a) * (1.0 / slope - 1.0) + 2.0).max(1e-4));
        let k = 2.0 * sqrtf(a) * alpha;
        self.set_coeffs(
            a * ((a + 1.0) - (a - 1.0) * cos_w0 + k),
            2.0 * a * ((a - 1.0) - (a + 1.0) * cos_w0),
            a * ((a + 1.0) - (a - 1.0) * cos_w0 - k),
            (a + 1.0) + (a - 1.0) * cos_w0 + k,
            -2.0 * ((a - 1.0) + (a + 1.0) * cos_w0),
            (a + 1.0) + (a - 1.0) * cos_w0 - k,
        );
    }

    pub fn set_peaking(&mut self, sr: f32, freq: f32, q: f32, db_gain: f32) {
        if db_gain.abs() < 0.01 {
            self.set_bypass();
            return;
        }
        let a = powf(10.0, db_gain / 40.0);
        let f = freq.clamp(20.0, sr * 0.45);
        let w0 = 2.0 * core::f32::consts::PI * f / sr;
        let cos_w0 = cosf(w0);
        let alpha = sinf(w0) / (2.0 * q.max(0.1));
        self.set_coeffs(
            1.0 + alpha * a,
            -2.0 * cos_w0,
            1.0 - alpha * a,
            1.0 + alpha / a,
            -2.0 * cos_w0,
            1.0 - alpha / a,
        );
    }

    #[inline]
    fn set_coeffs(&mut self, b0: f32, b1: f32, b2: f32, a0: f32, a1: f32, a2: f32) {
        let inv = 1.0 / a0;
        self.b0 = b0 * inv;
        self.b1 = b1 * inv;
        self.b2 = b2 * inv;
        self.a1 = a1 * inv;
        self.a2 = a2 * inv;
    }

    #[inline]
    pub fn process(&mut self, x: f32) -> f32 {
        let y = self.b0 * x + self.z1;
        self.z1 = self.b1 * x - self.a1 * y + self.z2;
        self.z2 = self.b2 * x - self.a2 * y;
        if !y.is_finite() {
            self.reset();
            return 0.0;
        }
        y
    }
}
