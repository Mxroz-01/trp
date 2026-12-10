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
    this.blocks = 0;
    this.inSqAcc = 0;
    this.outSqAcc = 0;
    this.sampAcc = 0;

    this.port.onmessage = (e) => {
      const msg = e.data || {};
      if (msg.type === 'init' && msg.wasmBytes) {
        WebAssembly.instantiate(msg.wasmBytes)
          .then((res) => {
            this.exports = res.instance.exports;
            this.ptr = this.exports.dsp_new(sampleRate);
            this.bufPtr = this.exports.dsp_alloc(128);
            if (!this.ptr || !this.bufPtr) {
              throw new Error('WASM allocator returned null pointer');
            }
            this.refreshView();
            if (this.pendingParams) this.applyParams(this.pendingParams);
            this.port.postMessage({ type: 'ready' });
          })
          .catch((err) => {
            this.port.postMessage({ type: 'error', reason: String(err && err.message ? err.message : err) });
          });
      } else if (msg.type === 'params' && msg.params) {
        if (this.exports && this.ptr) this.applyParams(msg.params);
        else this.pendingParams = msg.params;
      }
    };
  }

  refreshView() {
    if (!this.exports || !this.bufPtr) return;
    if (!this.memView || this.memView.buffer !== this.exports.memory.buffer) {
      this.memView = new Float32Array(this.exports.memory.buffer, this.bufPtr, 128);
    }
  }

  applyParams(p) {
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
    const inp = inputs[0] && inputs[0][0];
    const out = outputs[0] && outputs[0][0];
    if (!inp || !out) return true;

    let inSq = 0;
    for (let i = 0; i < inp.length; i++) inSq += inp[i] * inp[i];

    if (this.exports && this.ptr && this.bufPtr) {
      try {
        this.refreshView();
        this.memView.set(inp);
        this.exports.dsp_process(this.ptr, this.bufPtr, inp.length);
        out.set(this.memView);
      } catch (err) {
        out.set(inp);
        this.port.postMessage({ type: 'error', reason: String(err && err.message ? err.message : err) });
        return false;
      }
    } else {
      out.set(inp);
    }

    let outSq = 0;
    for (let i = 0; i < out.length; i++) outSq += out[i] * out[i];

    this.inSqAcc += inSq;
    this.outSqAcc += outSq;
    this.sampAcc += inp.length;
    this.blocks += 1;
    if (this.blocks >= 8 && this.sampAcc > 0) {
      const inRms = Math.sqrt(this.inSqAcc / this.sampAcc);
      const outRms = Math.sqrt(this.outSqAcc / this.sampAcc);
      this.port.postMessage({ type: 'telemetry', inRms, outRms });
      this.blocks = 0;
      this.inSqAcc = 0;
      this.outSqAcc = 0;
      this.sampAcc = 0;
    }
    return true;
  }
}

registerProcessor('mcboys-dsp', McBoysWasmWorklet);
