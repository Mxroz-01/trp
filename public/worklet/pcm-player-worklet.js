// Pre-allocated zero-GC jitter buffer worklet for Path B (native Rust Oboe -> WebView PCM feed)
class PcmPlayerProcessor extends AudioWorkletProcessor {
  constructor() {
    super();
    this.cap = 8192;
    this.ring = new Float32Array(this.cap);
    this.rIdx = 0;
    this.wIdx = 0;
    this.count = 0;
    this.minPrefill = Math.round(sampleRate * 0.020);
    this.maxFill = Math.round(sampleRate * 0.120);
    this.primed = false;
    this.underruns = 0;
    this.overruns = 0;
    this.outSqAcc = 0;
    this.sampAcc = 0;
    this.maxPeak = 0;
    this.lastTelemetryTime = 0;

    this.port.onmessage = (e) => {
      const msg = e.data || {};
      if (msg.type === 'pcm' && msg.samples) {
        const s = msg.samples;
        for (let i = 0; i < s.length; i++) {
          if (this.count >= this.maxFill) {
            // Overrun: advance read pointer to drop oldest sample cleanly
            this.rIdx = (this.rIdx + 1) % this.cap;
            this.count -= 1;
            this.overruns += 1;
          }
          this.ring[this.wIdx] = s[i];
          this.wIdx = (this.wIdx + 1) % this.cap;
          this.count += 1;
        }
      }
    };
    this.port.postMessage({ type: 'ready' });
  }

  process(_inputs, outputs) {
    const out = outputs[0] && outputs[0][0];
    if (!out) return true;

    if (!this.primed) {
      if (this.count >= this.minPrefill) {
        this.primed = true;
      } else {
        out.fill(0);
        return true;
      }
    }

    let outSq = 0;
    for (let i = 0; i < out.length; i++) {
      let v = 0;
      if (this.count > 0) {
        v = this.ring[this.rIdx];
        this.rIdx = (this.rIdx + 1) % this.cap;
        this.count -= 1;
      } else {
        this.underruns += 1;
        this.primed = false;
      }
      out[i] = v;
      outSq += v * v;
      const a = Math.abs(v);
      if (a > this.maxPeak) this.maxPeak = a;
    }

    this.outSqAcc += outSq;
    this.sampAcc += out.length;
    if (currentTime - this.lastTelemetryTime >= 0.20 && this.sampAcc > 0) {
      const outRms = Math.sqrt(this.outSqAcc / this.sampAcc);
      const fillMs = Math.round((this.count / sampleRate) * 1000);
      this.port.postMessage({
        type: 'telemetry',
        fillMs,
        underruns: this.underruns,
        overruns: this.overruns,
        outRms,
        peak: this.maxPeak,
      });
      this.lastTelemetryTime = currentTime;
      this.outSqAcc = 0;
      this.sampAcc = 0;
      this.maxPeak = 0;
    }
    return true;
  }
}

registerProcessor('pcm-player', PcmPlayerProcessor);
