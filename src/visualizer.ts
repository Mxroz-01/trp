import type { TelemetryFrame } from './bridge';

export class CanvasVisualizer {
  private smoothBands = new Float32Array(32);
  private smoothWave = new Float32Array(64);
  private accent = '#4DB8FF';

  setAccent(color: string) {
    this.accent = color || '#4DB8FF';
  }

  draw(canvas: HTMLCanvasElement, frame: TelemetryFrame) {
    const ctx = canvas.getContext('2d');
    if (!ctx) return;

    const dpr = window.devicePixelRatio || 1;
    const rect = canvas.getBoundingClientRect();
    const w = Math.max(100, Math.floor(rect.width * dpr));
    const h = Math.max(60, Math.floor(rect.height * dpr));
    if (canvas.width !== w || canvas.height !== h) {
      canvas.width = w;
      canvas.height = h;
    }

    ctx.clearRect(0, 0, w, h);

    // Center datum hairline
    ctx.strokeStyle = 'rgba(255,255,255,0.12)';
    ctx.lineWidth = dpr;
    ctx.beginPath();
    ctx.moveTo(0, h / 2);
    ctx.lineTo(w, h / 2);
    ctx.stroke();

    const color = frame.is_clipping ? '#FF3B30' : frame.is_live ? this.accent : 'rgba(130,150,180,0.45)';
    const slotW = w / 32;

    for (let i = 0; i < 32; i++) {
      const target = frame.is_live ? (frame.bands[i] ?? 0) : 0;
      this.smoothBands[i] = target > this.smoothBands[i]
        ? this.smoothBands[i] + (target - this.smoothBands[i]) * 0.58
        : this.smoothBands[i] * 0.85;

      const bh = Math.max(3 * dpr, this.smoothBands[i] * (h - 10 * dpr));
      ctx.fillStyle = color;
      ctx.globalAlpha = frame.is_live ? 0.58 : 0.25;
      ctx.fillRect(i * slotW + slotW * 0.2, h - bh, slotW * 0.6, bh);
    }

    // Glowing Oscilloscope
    ctx.globalAlpha = 1;
    ctx.strokeStyle = color;
    ctx.lineWidth = 2.2 * dpr;
    ctx.shadowBlur = frame.is_live ? 14 * dpr : 0;
    ctx.shadowColor = color;
    ctx.beginPath();
    for (let i = 0; i < 64; i++) {
      const target = frame.is_live ? Math.max(-1.4, Math.min(1.4, frame.wave[i] ?? 0)) : 0;
      this.smoothWave[i] = this.smoothWave[i] * 0.3 + target * 0.7;
      const x = (i / 63) * w;
      const y = h / 2 - this.smoothWave[i] * (h * 0.38);
      if (i === 0) ctx.moveTo(x, y);
      else ctx.lineTo(x, y);
    }
    ctx.stroke();
    ctx.shadowBlur = 0;
  }
}
