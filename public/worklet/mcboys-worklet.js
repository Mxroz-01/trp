// Single worklet source for both WebView virtual asset & fallback data-URI
// Param IDs match crates/mcboys-dsp/src/params.rs PARAM_TABLE 1:1
const PARAM_MAP = [
  [0, 'fx_enabled', 1],
  [1, 'muted', 1],
  [2, 'badness', 0],
  [10, 'input_bypass', 1],
  [11, 'pre_gain', 0],
  [12, 'gate_enabled', 1],
  [13, 'gate_thresh_db', 0],
  [20, 'overdrive_bypass', 1],
  [21, 'hard_drive', 0],
  [22, 'hard_tone', 0],
  [23, 'diode_drive', 0],
  [24, 'diode_tone', 0],
  [25, 'fold_drive', 0],
  [26, 'fold_tone', 0],
  [30, 'bitcrush_bypass', 1],
  [31, 'bit_depth', 0],
  [32, 'sample_rate_hz', 0],
  [33, 'bitcrush_mix', 0],
  [40, 'ringmod_bypass', 1],
  [41, 'carrier_hz', 0],
  [42, 'ring_mix', 0],
  [43, 'shift_mix', 0],
  [50, 'bass_bypass', 1],
  [51, 'sub_mix', 0],
  [52, 'low_shelf_db', 0],
  [53, 'bass_clip_drive', 0],
  [60, 'maximizer_bypass', 1],
  [61, 'max_ratio', 0],
  [62, 'max_attack_ms', 0],
  [63, 'max_thresh_db', 0],
  [64, 'max_makeup_db', 0],
  [70, 'pitch_bypass', 1],
  [71, 'pitch_semitones', 0],
  [72, 'formant_shift', 0],
  [80, 'comb_bypass', 1],
  [81, 'delay_ms', 0],
  [82, 'feedback_pct', 0],
  [83, 'comb_mix', 0],
  [90, 'noise_bypass', 1],
  [91, 'noise_level', 0],
  [92, 'pink_balance', 0],
  [93, 'noise_voice_gated', 1],
  [100, 'punch_bypass', 1],
  [101, 'punch_thresh', 0],
  [102, 'punch_post_gain', 0],
];

class McBoysWasmWorklet extends AudioWorkletProcessor {
  constructor() {
    super();
    this.exports = null;
    this.ptr = 0;
    this.bufPtr = 0;
    this.memView = null;
    this.pendingParams = null;
    this.inSqAcc = 0;
    this.outSqAcc = 0;
    this.sampAcc = 0;
    this.maxPeak = 0;
    this.clipCount = 0;
    this.lastTelemetryTime = 0;
    this.lastErrTime = -10;

    this.port.onmessage = (e) => {
      const msg = e.data || {};
      if (msg.type === 'init' && msg.wasmBytes) {
        WebAssembly.instantiate(msg.wasmBytes)
          .then((res) => this.bootExports(res.instance.exports))
          .catch((err) => {
            this.port.postMessage({ type: 'error', reason: String(err && err.message ? err.message : err) });
          });
      } else if (msg.type === 'module' && msg.wasmModule) {
        WebAssembly.instantiate(msg.wasmModule)
          .then((inst) => this.bootExports((inst.exports ? inst : inst.instance).exports))
          .catch((err) => {
            this.port.postMessage({ type: 'error', reason: String(err && err.message ? err.message : err) });
          });
      } else if (msg.type === 'params' && msg.params) {
        if (this.exports && this.ptr) this.applyParams(msg.params);
        else this.pendingParams = msg.params;
      }
    };
  }

  bootExports(exp) {
    this.exports = exp;
    this.ptr = exp.dsp_new(sampleRate);
    this.bufPtr = exp.dsp_alloc(128);
    if (!this.ptr || !this.bufPtr) {
      throw new Error('WASM allocator returned null pointer');
    }
    this.refreshView();
    // 128-zero self-test before claiming ready
    this.memView.fill(0);
    exp.dsp_process(this.ptr, this.bufPtr, 128);
    for (let i = 0; i < 128; i++) {
      if (!Number.isFinite(this.memView[i])) {
        throw new Error('WASM self-check produced non-finite output');
      }
    }
    if (exp.dsp_reset) exp.dsp_reset(this.ptr);
    if (this.pendingParams) {
      this.applyParams(this.pendingParams);
      this.pendingParams = null;
    }
    this.port.postMessage({ type: 'ready' });
  }

  refreshView() {
    if (!this.exports || !this.bufPtr) return;
    if (!this.memView || this.memView.buffer !== this.exports.memory.buffer) {
      this.memView = new Float32Array(this.exports.memory.buffer, this.bufPtr, 128);
    }
  }

  applyParams(raw) {
    const p = raw && raw.rack ? raw.rack : raw;
    const w = this.exports;
    const r = this.ptr;
    if (!w || !r || !p) return;
    for (let i = 0; i < PARAM_MAP.length; i++) {
      const [id, key, isBool] = PARAM_MAP[i];
      if (p[key] !== undefined) {
        w.dsp_set_param(r, id, isBool ? (p[key] ? 1 : 0) : Number(p[key]));
      }
    }
  }

  process(inputs, outputs) {
    const chList = inputs[0];
    const out = outputs[0] && outputs[0][0];
    if (!out) return true;
    let firstCh = null;
    if (chList) {
      for (let k = 0; k < chList.length; k++) {
        if (chList[k] && chList[k].length > 0) {
          firstCh = chList[k];
          break;
        }
      }
    }
    if (!firstCh) {
      out.fill(0);
      return true;
    }

    const len = firstCh.length;
    let inp = firstCh;
    if (chList.length > 1) {
      if (!this.mixBuf || this.mixBuf.length < len) {
        this.mixBuf = new Float32Array(len);
      }
      const mix = this.mixBuf;
      mix.fill(0, 0, len);
      for (let k = 0; k < chList.length; k++) {
        const c = chList[k];
        if (!c) continue;
        const m = len < c.length ? len : c.length;
        for (let i = 0; i < m; i++) mix[i] += c[i];
      }
      inp = mix.length === len ? mix : mix.subarray(0, len);
    }

    let inSq = 0;
    for (let i = 0; i < len; i++) inSq += inp[i] * inp[i];

    let nonFinite = false;
    let outSq = 0;
    if (this.exports && this.ptr && this.bufPtr) {
      try {
        this.refreshView();
        this.memView.set(inp);
        this.exports.dsp_process(this.ptr, this.bufPtr, inp.length);
        for (let i = 0; i < inp.length; i++) {
          const v = this.memView[i];
          if (!Number.isFinite(v)) {
            nonFinite = true;
            break;
          }
          const a = Math.abs(v);
          outSq += v * v;
          if (a > this.maxPeak) this.maxPeak = a;
          if (a >= 0.985) this.clipCount += 1;
          // Hard-clip strictly to [-1, 1] at WebRTC PCM boundary so post-gain > 1.0 never wraps libwebrtc i16
          out[i] = v > 1.0 ? 1.0 : (v < -1.0 ? -1.0 : v);
        }
        if (nonFinite) {
          out.fill(0);
          outSq = 0;
          if (this.exports.dsp_reset) this.exports.dsp_reset(this.ptr);
          if (currentTime - this.lastErrTime >= 2.0) {
            this.lastErrTime = currentTime;
            this.port.postMessage({ type: 'error', reason: 'non-finite output (reset DSP)' });
          }
        }
      } catch (err) {
        out.fill(0);
        this.port.postMessage({ type: 'error', reason: String(err && err.message ? err.message : err) });
        return false;
      }
    } else {
      out.fill(0);
    }

    this.inSqAcc += inSq;
    this.outSqAcc += outSq;
    this.sampAcc += inp.length;
    if (currentTime - this.lastTelemetryTime >= 0.20 && this.sampAcc > 0) {
      const inRms = Math.sqrt(this.inSqAcc / this.sampAcc);
      const outRms = Math.sqrt(this.outSqAcc / this.sampAcc);
      this.port.postMessage({
        type: 'telemetry',
        inRms,
        outRms,
        peak: this.maxPeak,
        clips: this.clipCount,
      });
      this.lastTelemetryTime = currentTime;
      this.inSqAcc = 0;
      this.outSqAcc = 0;
      this.sampAcc = 0;
      this.maxPeak = 0;
    }
    return true;
  }
}

registerProcessor('mcboys-dsp', McBoysWasmWorklet);
