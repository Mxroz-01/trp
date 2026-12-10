import './styles.css';
import {
  AppSettings,
  CustomPreset,
  DiagnosticsSnapshot,
  discoverPcRelay,
  exportProfileJson,
  exportRackJson,
  getDiagnostics,
  getFullState,
  getUdpStats,
  importProfileJson,
  importRackJson,
  isTauri,
  loadPcmWorkletJs,
  loadWasmWorkletBase64,
  loadWorkletJs,
  markTutorialSeen,
  MicTestResult,
  onEvent,
  onTelemetry,
  openAppSettings,
  openDiscordWebView,
  openSelfTestWebView,
  PermissionStatus,
  RackParams,
  requestPermissions,
  resetTutorialSeen,
  runMicTest,
  saveCustomPreset,
  saveProfile,
  saveSettings,
  setBadness,
  applyPreset,
  startNativeAudio,
  stopNativeAudio,
  TelemetryFrame,
  toggleFloatingOverlay,
  UdpStats,
  updateRackParams,
  UserProfile,
} from './bridge';
import { CanvasVisualizer } from './visualizer';

type TabId = 'home' | 'rack' | 'vis' | 'presets' | 'discord' | 'profile';

interface TutorialCue {
  t: number;
  d: number;
  title?: string;
  text: string;
}

const DEFAULT_CUES: TutorialCue[] = [
  { t: 0, d: 4, title: '✦·₊ 𝑻𝑹𝑷 · DESTROY YOUR MIC', text: 'TRP — Destroy your mic in Discord' },
  { t: 4, d: 8, title: 'STEP 1 · SAFE OUTPUT ROUTE', text: 'Step 1: Output = Built-in Discord' },
  { t: 12, d: 6, title: 'STEP 2 · GRANT MICROPHONE', text: 'Step 2: Allow the microphone' },
  { t: 18, d: 10, title: 'STEP 3 · SIGN IN TO DISCORD', text: 'Step 3: Log in (QR from another device is easiest)' },
  { t: 28, d: 16, title: 'STEP 4 · DISABLE DISCORD FILTERS', text: 'Step 4: Turn OFF noise suppression, echo cancel, AGC, auto sensitivity' },
  { t: 44, d: 10, title: 'STEP 5 · VERIFY GREEN HUD CHIP', text: 'Step 5: Join a voice channel — chip must be GREEN' },
  { t: 54, d: 10, title: 'STEP 6 · LIVE FLOATING BUBBLE', text: 'Step 6: Control it live with the bubble' },
  { t: 64, d: 8, title: 'HEADPHONES RECOMMENDED', text: 'Use headphones for the full sound. Your mic never plays on your speaker.' },
];

const BOOT_TIPS = [
  'Voice effects run inside Built-in Discord WebView with zero phone-speaker playback.',
  'Slide BADNESS past 85% to unlock ring-mod scream & sub detonation.',
  'No limiter. No safety ceiling. Plug in headphones before enabling monitor.',
  'Use Path C (PC UDP Relay) to stream directly into PC MCBoysMic -> VB-Cable.',
];

class McBoysApp {
  private root = document.getElementById('app')!;
  private tab: TabId = 'home';
  private profile!: UserProfile;
  private settings!: AppSettings;
  private rack!: RackParams;
  private customPresets: CustomPreset[] = [];
  private presetNames: string[] = ['Loud', 'Destroyed', 'Demon', 'Robot Scream', 'Bass Nuke', 'Total Annihilation'];
  private mics: string[] = [];
  private activeInputRoute = 'Default';
  private isLive = false;
  private activePath: 'none' | 'native' | 'discord_web_view' = 'none';
  private hasHeadset = false;
  private wasmB64 = '';
  private workletJs = '';
  private pcmWorkletJs = '';
  private activePreset = 'Destroyed';
  private showSettingsSheet = false;
  private statusBanner = '';
  private diag: DiagnosticsSnapshot = {};
  private udpStats: UdpStats = { streaming: false, target: '', send_mode: 'raw', packets_sent: 0, pkt_per_sec: 0, last_seq: 0 };
  private micTestResult: MicTestResult | null = null;
  private testingMic = false;
  private tutorialCleanup: (() => void) | null = null;
  private visualizer = new CanvasVisualizer();

  async init() {
    try {
      const bgVid = document.getElementById('bgVideo') as HTMLVideoElement | null;
      bgVid?.pause();

      this.renderSplash();
      const minWait = new Promise((r) => setTimeout(r, 2000));

      this.setSplashStage(25, 'Booting DSP...');
      const state = await getFullState();
      this.profile = state.bundle.profile;
      this.settings = state.bundle.settings;
      this.rack = state.bundle.rack;
      this.customPresets = state.bundle.custom_presets;
      this.presetNames = state.preset_names;
      this.activePreset = this.presetNames[this.settings.active_preset_idx] ?? 'Destroyed';
      this.mics = state.mics;
      this.activeInputRoute = state.active_input_route || 'Default';
      this.isLive = state.is_live;
      this.activePath = state.active_path;
      this.hasHeadset = state.has_headset;
      document.documentElement.style.setProperty('--accent', this.profile.accent_color || '#4DB8FF');
      this.visualizer.setAccent(this.profile.accent_color || '#4DB8FF');

      this.setSplashStage(58, 'Loading WASM & PCM worklets...');
      const [wB64, wJs, pJs] = await Promise.all([
        loadWasmWorkletBase64(),
        loadWorkletJs(),
        loadPcmWorkletJs(),
      ]);
      this.wasmB64 = wB64;
      this.workletJs = wJs;
      this.pcmWorkletJs = pJs;

      this.setSplashStage(82, 'Warming Discord bridge...');
      this.setupGyroParallax();
      this.wireEvents();

      this.setSplashStage(100, 'Restoring profile...');
      await minWait;

      const splash = document.getElementById('splashOverlay');
      if (splash) {
        splash.querySelector('video')?.pause();
        splash.classList.add('done');
        setTimeout(() => splash.remove(), 550);
      }
      bgVid?.play().catch(() => {});

      if (!this.profile.onboarded) {
        this.renderOnboarding();
      } else {
        this.renderMain();
      }
    } catch (err) {
      this.root.innerHTML = `<div class="glass-card" style="margin:24px;padding:18px;border-color:#ff3b30"><h3>Startup Recovery</h3><pre style="white-space:pre-wrap;font-size:11px;color:#ffb4b0">${String(err)}</pre></div>`;
    }
  }

  private wireEvents() {
    onTelemetry((frame: TelemetryFrame) => {
      const cvs = document.getElementById('scopeCanvas') as HTMLCanvasElement | null;
      if (cvs) this.visualizer.draw(cvs, frame);
      const led = document.getElementById('topLed');
      if (led) {
        led.className = 'led ' + (frame.is_clipping ? 'clip' : frame.is_live ? 'live' : '');
      }
      const inBar = document.getElementById('inBar') as HTMLElement | null;
      const outBar = document.getElementById('outBar') as HTMLElement | null;
      if (inBar) inBar.style.width = `${Math.min(100, frame.in_peak * 100)}%`;
      if (outBar) {
        outBar.style.width = `${Math.min(100, frame.out_peak * 35)}%`;
        outBar.style.background = frame.is_clipping ? '#FF3B30' : 'var(--accent)';
      }
      document.querySelectorAll<HTMLElement>('.stage-meter-fill').forEach((el, idx) => {
        const pk = frame.stage_peaks[idx] ?? 0;
        el.style.width = `${Math.min(100, pk * 45)}%`;
        el.style.background = pk >= 0.985 ? '#FF3B30' : 'var(--accent)';
      });
    });

    onEvent<RackParams>('rack-changed', (next) => {
      this.rack = next;
      const valEl = document.getElementById('badnessVal');
      const sl = document.getElementById('badnessSlider') as HTMLInputElement | null;
      if (valEl) valEl.textContent = `${Math.round(next.badness)}%`;
      if (sl) sl.value = String(next.badness);
      if (this.tab === 'rack' || this.tab === 'presets') this.renderTab();
    });

    onEvent<{ running: boolean }>('overlay-state', (ev) => {
      this.settings.overlay_enabled = ev.running;
      const btn = document.getElementById('ovBtn');
      if (btn) btn.textContent = ev.running ? '✕ HIDE BUBBLE' : '🫧 FLOATING BUBBLE';
    });

    onEvent<AppSettings>('route-changed', async (next) => {
      this.settings = next;
      const fresh = await getFullState().catch(() => null);
      if (fresh) {
        this.hasHeadset = fresh.has_headset;
        this.activeInputRoute = fresh.active_input_route;
      }
      this.statusBanner = next.monitor_enabled
        ? 'Audio route updated.'
        : 'Audio route changed — local speaker monitoring stays blocked.';
      this.renderTab();
    });

    onEvent<'none' | 'native' | 'discord_web_view'>('path-changed', (p) => {
      this.activePath = p;
      this.isLive = p === 'native';
      this.renderMain();
    });

    setInterval(async () => {
      if (this.settings && this.settings.output_mode === 'udp' && this.isLive) {
        this.udpStats = await getUdpStats().catch(() => this.udpStats);
        const stEl = document.getElementById('udpStatusLine');
        if (stEl) {
          stEl.textContent = `Streaming -> ${this.udpStats.target} · ${this.udpStats.pkt_per_sec} pkt/s · Mode: ${this.udpStats.send_mode.toUpperCase()} · RTT n/a`;
        }
      }
    }, 1000);
  }

  private renderSplash() {
    const tip = BOOT_TIPS[Math.floor(Math.random() * BOOT_TIPS.length)];
    const el = document.createElement('div');
    el.id = 'splashOverlay';
    el.className = 'splash-overlay';
    el.innerHTML = `
      <video src="/assets/splash.mp4" autoplay muted loop playsinline style="position:absolute;inset:0;width:100%;height:100%;object-fit:cover;opacity:0.92;z-index:-2"></video>
      <div style="position:absolute;inset:0;background:linear-gradient(180deg,rgba(4,6,12,0.45) 0%,rgba(4,6,12,0.88) 100%);z-index:-1"></div>
      <img src="/assets/app_icon.png" class="splash-logo" alt="✦·₊ TRP" style="width:104px;height:104px;border-radius:50%;object-fit:cover;border:2px solid #4DB8FF" />
      <img src="/assets/brand_name.png" alt="✦·₊ TRP" style="height:44px;object-fit:contain;margin:10px 0 6px;filter:drop-shadow(0 0 14px #ff2e63)" />
      <div id="splashStage" style="font-size:11px;color:#4DB8FF;font-weight:800;letter-spacing:0.12em">INITIALIZING...</div>
      <div style="width:220px;height:4px;background:rgba(255,255,255,0.16);border-radius:4px;margin:14px 0;overflow:hidden">
        <div id="splashBar" style="height:100%;width:10%;background:#4DB8FF;transition:width 0.3s ease"></div>
      </div>
      <div style="max-width:280px;text-align:center;font-size:11px;color:rgba(255,255,255,0.78)">${tip}</div>
    `;
    document.body.appendChild(el);
  }

  private setSplashStage(pct: number, label: string) {
    const st = document.getElementById('splashStage');
    const bar = document.getElementById('splashBar');
    if (st) st.textContent = label.toUpperCase();
    if (bar) bar.style.width = `${pct}%`;
  }

  private setupGyroParallax() {
    window.addEventListener('deviceorientation', (e) => {
      const gx = Math.max(-14, Math.min(14, (e.gamma || 0) * 0.45));
      const gy = Math.max(-14, Math.min(14, ((e.beta || 35) - 35) * 0.35));
      const logo = document.getElementById('heroLogo');
      if (logo) logo.style.transform = `translate(${gx}px, ${gy}px)`;
    });
  }

  private haptic() {
    if ('vibrate' in navigator) navigator.vibrate(6);
  }

  private async ensureMicPermission(wantOverlay = false): Promise<PermissionStatus> {
    const p = await requestPermissions(wantOverlay);
    if (!p.mic) {
      this.statusBanner = p.permanently_denied
        ? 'Microphone permission permanently denied. Open App Settings -> Permissions -> Allow Microphone.'
        : 'Microphone permission is required. Please allow Microphone access.';
      this.renderMain();
    }
    return p;
  }

  private async launchDiscord() {
    try {
      await openDiscordWebView(this.wasmB64, this.workletJs, this.pcmWorkletJs);
    } catch (e) {
      this.statusBanner = String(e);
      this.renderMain();
    }
  }

  private async renderTutorial(manual: boolean, launchAfter: boolean) {
    this.tutorialCleanup?.();
    let cues: TutorialCue[] = DEFAULT_CUES;
    try {
      const r = await fetch('/assets/tutorial_cues.json');
      if (r.ok) cues = await r.json();
    } catch {}

    const overlay = document.createElement('div');
    overlay.id = 'tutorialOverlay';
    overlay.className = 'tutorial-overlay';
    overlay.innerHTML = `
      <div class="tutorial-frame">
        <video id="tutVideo" class="tutorial-video" playsinline preload="auto" src="/assets/tutorial.mp4"></video>
        <div id="tutSlides" class="tutorial-slide-deck" style="display:none"></div>
        <div style="position:relative;z-index:2;display:flex;justify-content:space-between;align-items:center;padding:12px">
          <div style="display:flex;align-items:center;gap:8px;background:rgba(6,9,16,0.75);padding:5px 10px;border-radius:999px;border:1px solid rgba(77,184,255,0.4)">
            <img src="/assets/app_icon.png" style="width:20px;height:20px;border-radius:50%" />
            <span style="font-size:10px;font-weight:900;color:#4DB8FF">HOW TO USE MIC</span>
          </div>
          <div style="display:flex;gap:6px">
            <button id="tutMuteBtn" class="btn" style="padding:6px 10px;font-size:11px">🔊</button>
            <button id="tutSkipBtn" class="btn primary" style="padding:6px 12px;font-size:11px;visibility:hidden">SKIP ▶</button>
          </div>
        </div>
        <div style="position:relative;z-index:2;padding:12px">
          <div id="tutCaption" class="tutorial-caption">${cues[0]?.text || ''}</div>
          <div style="height:4px;background:rgba(255,255,255,0.18);border-radius:4px;margin-top:8px;overflow:hidden">
            <div id="tutBar" style="height:100%;width:0%;background:#4DB8FF;transition:width 0.2s linear"></div>
          </div>
          <div id="tutDots" style="display:flex;justify-content:center;gap:6px;margin-top:8px">
            ${cues.map((_, i) => `<span class="tut-dot" data-i="${i}" style="width:7px;height:7px;border-radius:50%;background:rgba(255,255,255,0.28)"></span>`).join('')}
          </div>
        </div>
      </div>
    `;
    document.body.appendChild(overlay);

    const vid = document.getElementById('tutVideo') as HTMLVideoElement;
    const slidesEl = document.getElementById('tutSlides')!;
    const capEl = document.getElementById('tutCaption')!;
    const barEl = document.getElementById('tutBar')!;
    const skipBtn = document.getElementById('tutSkipBtn')!;
    const muteBtn = document.getElementById('tutMuteBtn')!;
    const dots = Array.from(overlay.querySelectorAll<HTMLElement>('.tut-dot'));

    let finished = false;
    let markedSeen = false;
    let slideTimer: number | null = null;
    const markOnce = () => {
      if (!manual && !markedSeen) {
        markedSeen = true;
        this.settings.tutorial_seen = true;
        markTutorialSeen().catch(() => {});
      }
    };

    const finishTutorial = async (shouldLaunch: boolean) => {
      if (finished) return;
      finished = true;
      this.tutorialCleanup?.();
      this.tutorialCleanup = null;
      overlay.style.opacity = '0';
      overlay.style.transform = 'scale(1.06)';
      overlay.style.transition = 'opacity 0.22s ease, transform 0.22s ease';
      setTimeout(() => overlay.remove(), 230);
      if (shouldLaunch) {
        await this.launchDiscord();
      }
    };

    const showSkipTimer = window.setTimeout(() => {
      skipBtn.style.visibility = 'visible';
    }, 2000);

    const onKey = (ev: KeyboardEvent) => {
      if (ev.key === 'Escape' || ev.key === 'BrowserBack') {
        ev.preventDefault();
        finishTutorial(launchAfter);
      }
    };
    const onPop = () => finishTutorial(launchAfter);
    const onVis = () => {
      if (!vid || slidesEl.style.display !== 'none') return;
      if (document.hidden) vid.pause();
      else vid.play().catch(() => {});
    };

    window.history.pushState({ trpTutorial: true }, '');
    window.addEventListener('keydown', onKey);
    window.addEventListener('popstate', onPop);
    document.addEventListener('visibilitychange', onVis);

    this.tutorialCleanup = () => {
      clearTimeout(showSkipTimer);
      if (slideTimer) clearInterval(slideTimer);
      window.removeEventListener('keydown', onKey);
      window.removeEventListener('popstate', onPop);
      document.removeEventListener('visibilitychange', onVis);
      vid.pause();
    };

    skipBtn.onclick = () => {
      this.haptic();
      markOnce();
      finishTutorial(launchAfter);
    };

    muteBtn.onclick = () => {
      vid.muted = !vid.muted;
      muteBtn.textContent = vid.muted ? '🔇 UNMUTE' : '🔊';
    };

    const setDot = (idx: number) => {
      dots.forEach((d, i) => {
        d.style.background = i === idx ? '#4DB8FF' : 'rgba(255,255,255,0.28)';
      });
    };

    const startSlideFallback = () => {
      vid.style.display = 'none';
      slidesEl.style.display = 'flex';
      muteBtn.style.display = 'none';
      markOnce();
      let idx = 0;
      const icons = ['💥', '📱', '🎙️', '📷', '🎚️', '🟢', '🫧', '🎧'];
      const drawSlide = () => {
        const c = cues[idx];
        slidesEl.innerHTML = `
          <div style="font-size:48px;margin-bottom:12px">${icons[idx % icons.length]}</div>
          <div style="font-size:12px;font-weight:900;color:#4DB8FF;letter-spacing:0.1em;margin-bottom:8px">${c.title || ''}</div>
          <div class="glass-card" style="padding:16px;font-size:15px;font-weight:800;line-height:1.45">${c.text}</div>
        `;
        capEl.textContent = `Slide ${idx + 1} / ${cues.length}`;
        barEl.style.width = `${Math.round(((idx + 1) / cues.length) * 100)}%`;
        setDot(idx);
      };
      drawSlide();
      slideTimer = window.setInterval(() => {
        idx += 1;
        if (idx >= cues.length) {
          finishTutorial(launchAfter);
        } else {
          drawSlide();
        }
      }, 4000);
    };

    vid.onclick = () => {
      if (vid.paused) vid.play().catch(() => {});
      else vid.pause();
    };
    vid.onplaying = () => markOnce();
    vid.ontimeupdate = () => {
      const t = vid.currentTime || 0;
      const dur = vid.duration && Number.isFinite(vid.duration) ? vid.duration : 72;
      barEl.style.width = `${Math.min(100, (t / dur) * 100)}%`;
      const idx = cues.findIndex((c) => t >= c.t && t < c.t + c.d);
      if (idx >= 0) {
        capEl.textContent = cues[idx].text;
        setDot(idx);
      }
    };
    vid.onended = () => finishTutorial(launchAfter);
    vid.onerror = () => startSlideFallback();

    try {
      vid.muted = false;
      await vid.play();
      markOnce();
    } catch {
      try {
        vid.muted = true;
        muteBtn.textContent = '🔇 UNMUTE';
        await vid.play();
        markOnce();
      } catch {
        startSlideFallback();
      }
    }
  }

  private async startTutorial(manual: boolean) {
    await this.renderTutorial(manual, !manual);
  }

  private renderOnboarding() {
    this.root.innerHTML = `
      <div class="screen-scroll" style="justify-content:center;padding:12px">
        <div class="glass-card" style="padding:22px">
          <div style="display:flex;align-items:center;gap:12px;margin-bottom:14px">
            <img id="obAvatarPrev" src="${this.profile.avatar_data_url}" class="avatar-ring" style="width:54px;height:54px" />
            <div>
              <div style="font-size:11px;color:var(--accent);font-weight:800">PROFILE SETUP</div>
              <h2 style="margin:2px 0 0">CUSTOMIZE YOUR ID</h2>
            </div>
          </div>
          <label style="font-size:11px;color:#aaa">USERNAME</label>
          <input id="obUser" value="${this.profile.username}" style="width:100%;padding:10px;border-radius:10px;background:#0d131f;border:1px solid #33ffffff;color:#fff;margin:4px 0 10px" />
          <label style="font-size:11px;color:#aaa">TROLL TITLE</label>
          <input id="obTitle" value="${this.profile.troll_title}" style="width:100%;padding:10px;border-radius:10px;background:#0d131f;border:1px solid #33ffffff;color:#fff;margin:4px 0 10px" />
          <div style="display:flex;gap:10px;align-items:center;margin-bottom:12px">
            <div style="flex:1">
              <label style="font-size:11px;color:#aaa">AVATAR PHOTO</label>
              <input id="obAvatarFile" type="file" accept="image/*" style="width:100%;font-size:11px;margin-top:4px" />
            </div>
            <div>
              <label style="font-size:11px;color:#aaa">ACCENT</label><br/>
              <input id="obAccent" type="color" value="${this.profile.accent_color}" style="height:32px;width:54px;border:none;background:none" />
            </div>
          </div>
          <button id="obSave" class="btn primary" style="width:100%;padding:14px">ENTER ✦·₊ 𝑻𝑹𝑷 ▶</button>
        </div>
      </div>
    `;

    (document.getElementById('obAvatarFile') as HTMLInputElement).onchange = (ev) => {
      const f = (ev.target as HTMLInputElement).files?.[0];
      if (!f) return;
      const img = new Image();
      img.onload = () => {
        const c = document.createElement('canvas');
        c.width = 256; c.height = 256;
        const ctx = c.getContext('2d')!;
        ctx.beginPath(); ctx.arc(128, 128, 128, 0, Math.PI * 2); ctx.clip();
        const sz = Math.min(img.width, img.height);
        ctx.drawImage(img, (img.width - sz) / 2, (img.height - sz) / 2, sz, sz, 0, 0, 256, 256);
        const cropped = c.toDataURL('image/png');
        this.profile.avatar_data_url = cropped;
        (document.getElementById('obAvatarPrev') as HTMLImageElement).src = cropped;
      };
      img.src = URL.createObjectURL(f);
    };

    document.getElementById('obSave')!.onclick = async () => {
      this.haptic();
      this.profile.username = (document.getElementById('obUser') as HTMLInputElement).value.trim() || 'TRP';
      this.profile.troll_title = (document.getElementById('obTitle') as HTMLInputElement).value.trim() || 'Ear Destroyer';
      this.profile.accent_color = (document.getElementById('obAccent') as HTMLInputElement).value;
      this.profile.onboarded = true;
      document.documentElement.style.setProperty('--accent', this.profile.accent_color);
      this.visualizer.setAccent(this.profile.accent_color);
      await saveProfile(this.profile);
      await requestPermissions(false);
      this.renderMain();
    };
  }

  private renderMain() {
    const previewPill = !isTauri()
      ? `<span class="badge" style="border-color:#ff9f0a;color:#ffd60a">PREVIEW</span>`
      : '';
    this.root.innerHTML = `
      <div class="header-bar">
        <div class="profile-chip" id="hdrProfile">
          <img src="${this.profile.avatar_data_url}" class="avatar-ring" />
          <div>
            <div style="font-size:12px;font-weight:800;line-height:1.1">${this.profile.username}</div>
            <div style="font-size:9.5px;color:var(--accent);font-weight:700">${this.profile.troll_title}</div>
          </div>
        </div>
        <div style="display:flex;gap:8px;align-items:center">
          ${previewPill}
          <div class="status-pill"><span id="topLed" class="led ${this.isLive ? 'live' : ''}"></span><span>${this.isLive ? 'LIVE' : this.activePath === 'discord_web_view' ? 'DISCORD' : 'IDLE'}</span></div>
          <button id="gearBtn" class="btn" style="padding:7px 11px;border-radius:999px">⚙</button>
        </div>
      </div>
      ${this.statusBanner ? `<div id="bannerBox" class="glass-card" style="padding:10px 14px;margin-bottom:8px;border-color:#ff453a;font-size:11.5px;display:flex;justify-content:space-between;align-items:center;gap:8px"><span>${this.statusBanner}</span><button id="clrBanner" class="btn" style="padding:4px 10px;font-size:11px">✕</button></div>` : ''}
      <div id="tabBody" class="screen-scroll"></div>
      <div class="nav-bar">
        ${(['home', 'rack', 'vis', 'presets', 'discord', 'profile'] as TabId[])
          .map((t) => `<button class="nav-btn ${this.tab === t ? 'active' : ''}" data-tab="${t}">${t.toUpperCase()}</button>`)
          .join('')}
      </div>
    `;

    document.getElementById('clrBanner')?.addEventListener('click', () => {
      this.statusBanner = '';
      this.renderMain();
    });
    document.getElementById('hdrProfile')!.onclick = () => { this.tab = 'profile'; this.renderMain(); };
    document.getElementById('gearBtn')!.onclick = async () => {
      this.showSettingsSheet = !this.showSettingsSheet;
      if (this.showSettingsSheet) {
        this.diag = await getDiagnostics();
        this.udpStats = await getUdpStats().catch(() => this.udpStats);
      }
      this.renderTab();
    };
    document.querySelectorAll<HTMLButtonElement>('.nav-btn').forEach((b) => {
      b.onclick = () => {
        this.haptic();
        this.showSettingsSheet = false;
        this.tab = b.dataset.tab as TabId;
        this.renderMain();
      };
    });

    this.renderTab();
  }

  private renderTab() {
    const body = document.getElementById('tabBody')!;
    if (this.showSettingsSheet) {
      this.renderSettings(body);
      return;
    }
    switch (this.tab) {
      case 'home': return this.renderHome(body);
      case 'rack': return this.renderRack(body);
      case 'vis': return this.renderVisualizer(body);
      case 'presets': return this.renderPresets(body);
      case 'discord': return this.renderDiscord(body);
      case 'profile': return this.renderProfile(body);
    }
  }

  private renderHome(el: HTMLElement) {
    const monitorNote = this.settings.output_mode === 'discord'
      ? 'Route: Built-in Discord WebView only (official Discord Android app cannot be hooked without root).'
      : this.settings.output_mode === 'udp'
      ? `Route: PC UDP v2 Relay (${this.settings.udp_target}) -> PC VB-Cable -> Real PC Discord/Games.`
      : this.settings.monitor_enabled
      ? 'Route: Native Oboe + Headphones Monitor ONLY.'
      : 'Route: Native Oboe Meters Only (Speaker monitor blocked).';

    el.innerHTML = `
      <div id="heroLogo" style="text-align:center;padding:6px 0;animation:logoFloat 3.4s ease-in-out infinite">
        <img src="/assets/app_icon.png" style="width:86px;height:86px;border-radius:50%;object-fit:cover;border:2px solid var(--accent);box-shadow:0 0 22px var(--accent)" />
        <div><img src="/assets/brand_name.png" style="height:30px;margin-top:6px;filter:drop-shadow(0 0 10px #ff2e63)" /></div>
      </div>
      <div class="glass-card ${this.rack.fx_enabled ? 'active-fx' : ''}" style="padding:16px">
        <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:6px">
          <span style="font-size:11px;font-weight:800;color:var(--accent)">MASTER BADNESS (${this.activePreset})</span>
          <span id="badnessVal" style="font-size:20px;font-weight:900">${Math.round(this.rack.badness)}%</span>
        </div>
        <input id="badnessSlider" type="range" min="0" max="100" value="${this.rack.badness}" />
        <div style="display:flex;justify-content:space-between;font-size:9.5px;color:#88a;margin-top:4px">
          <span>CLEAN BOOST</span><span>DESTROYED</span><span>ANNIHILATION</span>
        </div>
      </div>

      <div class="glass-card" style="padding:14px">
        <canvas id="scopeCanvas" style="width:100%;height:76px;display:block"></canvas>
        <div style="margin-top:8px;font-size:10px;color:#aaa">IN PEAK</div>
        <div style="height:5px;background:rgba(255,255,255,0.14);border-radius:4px;overflow:hidden"><div id="inBar" style="height:100%;width:0%;background:var(--accent)"></div></div>
        <div style="margin-top:6px;font-size:10px;color:#aaa">OUT PEAK (UNCAPPED · NO LIMITER)</div>
        <div style="height:6px;background:rgba(255,255,255,0.14);border-radius:4px;overflow:hidden"><div id="outBar" style="height:100%;width:0%;background:var(--accent)"></div></div>
      </div>

      <div class="glass-card" style="padding:14px">
        <div style="font-size:11px;color:#9fb2c8;margin-bottom:6px">${monitorNote}</div>
        ${this.settings.output_mode === 'udp' ? `<div id="udpStatusLine" style="font-size:10.5px;color:#4DB8FF;margin-bottom:8px;font-weight:700">${this.isLive ? `Streaming -> ${this.settings.udp_target} · ${this.udpStats.pkt_per_sec} pkt/s` : `UDP Ready -> ${this.settings.udp_target}`}</div>` : ''}
        <label style="font-size:10px;color:#aaa;font-weight:800">MICROPHONE SOURCE (ACTIVE: ${this.activeInputRoute})</label>
        <select id="micSelect" style="width:100%;padding:9px;margin:6px 0 10px;border-radius:10px;background:#0d131f;border:1px solid #33ffffff;color:#fff">
          ${this.mics.map((m) => `<option ${this.settings.selected_mic === m ? 'selected' : ''} value="${m}">${m}</option>`).join('')}
        </select>
        <div style="display:grid;grid-template-columns:1fr 110px;gap:8px">
          <button id="startBtn" class="btn primary">${this.isLive ? '■ STOP ENGINE' : '▶ START ENGINE'}</button>
          <button id="panicBtn" class="btn danger">${this.rack.muted ? 'UNMUTE' : 'PANIC'}</button>
        </div>
        <div style="display:grid;grid-template-columns:1fr 1fr;gap:8px;margin-top:8px">
          <button id="ovBtn" class="btn">${this.settings.overlay_enabled ? '✕ HIDE BUBBLE' : '🫧 FLOATING BUBBLE'}</button>
          <button id="dcJump" class="btn">🎧 DISCORD MIC</button>
        </div>
      </div>
    `;

    const badSlider = document.getElementById('badnessSlider') as HTMLInputElement;
    badSlider.oninput = async () => {
      this.haptic();
      const v = Number(badSlider.value);
      document.getElementById('badnessVal')!.textContent = `${v}%`;
      this.rack = await setBadness(v);
    };

    (document.getElementById('micSelect') as HTMLSelectElement).onchange = async (e) => {
      this.settings.selected_mic = (e.target as HTMLSelectElement).value;
      this.settings = await saveSettings(this.settings);
    };

    document.getElementById('startBtn')!.onclick = async () => {
      this.haptic();
      this.statusBanner = '';
      if (this.isLive) {
        await stopNativeAudio();
        this.isLive = false;
      } else {
        const perm = await this.ensureMicPermission(false);
        if (!perm.mic) return;
        try {
          await startNativeAudio();
          this.isLive = true;
        } catch (err) {
          this.statusBanner = String(err);
        }
      }
      this.renderMain();
    };

    document.getElementById('panicBtn')!.onclick = async () => {
      this.haptic();
      this.rack.muted = !this.rack.muted;
      await updateRackParams(this.rack);
      this.renderHome(el);
    };

    document.getElementById('ovBtn')!.onclick = async () => {
      this.haptic();
      await toggleFloatingOverlay(!this.settings.overlay_enabled);
    };

    document.getElementById('dcJump')!.onclick = () => { this.tab = 'discord'; this.renderMain(); };
  }

  private renderRack(el: HTMLElement) {
    const stages: Array<{ title: string; key: keyof RackParams; body: () => string }> = [
      { title: '01 · INPUT STAGE (1-1000x + DC + GATE)', key: 'input_bypass', body: () => this.slider('Pre-Gain', 'pre_gain', 1, 1000, 1, 'x') + this.toggle('Noise Gate', 'gate_enabled') + this.slider('Gate dB', 'gate_thresh_db', -80, -6, 1, 'dB') },
      { title: '02 · 3-STAGE OVERDRIVE', key: 'overdrive_bypass', body: () => this.slider('Hard Clip', 'hard_drive', 0, 100, 1, '%') + this.slider('Hard Tone', 'hard_tone', 0.05, 1, 0.05, '') + this.slider('Diode', 'diode_drive', 0, 100, 1, '%') + this.slider('Diode Tone', 'diode_tone', 0.05, 1, 0.05, '') + this.slider('Wavefold', 'fold_drive', 0, 100, 1, '%') + this.slider('Fold Tone', 'fold_tone', 0.05, 1, 0.05, '') },
      { title: '03 · BITCRUSHER + SR REDUCER', key: 'bitcrush_bypass', body: () => this.slider('Bits', 'bit_depth', 1, 16, 0.5, 'b') + this.slider('Rate Hz', 'sample_rate_hz', 500, 48000, 100, 'Hz') + this.slider('Mix', 'bitcrush_mix', 0, 1, 0.05, '') },
      { title: '04 · RING MOD + FREQ SHIFTER', key: 'ringmod_bypass', body: () => this.slider('Carrier', 'carrier_hz', 20, 5000, 10, 'Hz') + this.slider('Ring Mix', 'ring_mix', 0, 1, 0.05, '') + this.slider('Shift Mix', 'shift_mix', 0, 1, 0.05, '') },
      { title: '05 · BASS DESTROYER (+30 dB)', key: 'bass_bypass', body: () => this.slider('Sub Oct', 'sub_mix', 0, 1.5, 0.05, '') + this.slider('Low Shelf', 'low_shelf_db', 0, 30, 0.5, 'dB') + this.slider('Hard Clip', 'bass_clip_drive', 1, 12, 0.5, 'x') },
      { title: '06 · 4-BAND MAXIMIZER (+40 dB)', key: 'maximizer_bypass', body: () => this.slider('Ratio', 'max_ratio', 1, 100, 1, ':1') + this.slider('Attack ms', 'max_attack_ms', 0, 25, 0.5, 'ms') + this.slider('Thresh dB', 'max_thresh_db', -55, -3, 1, 'dB') + this.slider('Makeup', 'max_makeup_db', 0, 40, 0.5, 'dB') },
      { title: '07 · PITCH + FORMANT (±24 st)', key: 'pitch_bypass', body: () => this.slider('Pitch st', 'pitch_semitones', -24, 24, 0.5, 'st') + this.slider('Formant', 'formant_shift', -12, 12, 0.5, '') },
      { title: '08 · FEEDBACK COMB (95%)', key: 'comb_bypass', body: () => this.slider('Delay ms', 'delay_ms', 1, 50, 0.5, 'ms') + this.slider('Feedback', 'feedback_pct', 0, 95, 1, '%') + this.slider('Mix', 'comb_mix', 0, 1, 0.05, '') },
      { title: '09 · VOICE-GATED NOISE LAYER', key: 'noise_bypass', body: () => this.slider('Level', 'noise_level', 0, 1.5, 0.05, '') + this.slider('Pink Mix', 'pink_balance', 0, 1, 0.05, '') + this.toggle('Voice Gated', 'noise_voice_gated') },
      { title: '10 · PUNCH CLIP + POST GAIN (NO LIMITER)', key: 'punch_bypass', body: () => this.slider('Clip Ceil', 'punch_thresh', 0.1, 1.0, 0.05, '') + this.slider('Post Gain', 'punch_post_gain', 1, 10, 0.2, 'x') },
    ];

    el.innerHTML = `
      <div class="glass-card" style="padding:10px;display:grid;grid-template-columns:1fr 1fr 1fr;gap:8px">
        <button id="rkBypassAll" class="btn" style="padding:10px;font-size:11px">BYPASS ALL</button>
        <button id="rkExport" class="btn" style="padding:10px;font-size:11px">EXPORT JSON</button>
        <button id="rkImport" class="btn" style="padding:10px;font-size:11px">IMPORT JSON</button>
      </div>
      ${stages.map((st) => `
      <div class="glass-card ${!this.rack[st.key] ? 'active-fx' : ''}" style="padding:14px">
        <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:8px">
          <span style="font-size:11.5px;font-weight:800">${st.title}</span>
          <label style="font-size:11px;color:#ff9f0a"><input type="checkbox" class="bypToggle" data-key="${st.key}" ${this.rack[st.key] ? 'checked' : ''}/> BYPASS</label>
        </div>
        <div style="height:4px;background:rgba(255,255,255,0.12);border-radius:3px;margin-bottom:8px;overflow:hidden"><div class="stage-meter-fill" style="height:100%;width:0%"></div></div>
        ${st.body()}
      </div>
    `).join('')}`;

    document.getElementById('rkBypassAll')!.onclick = async () => {
      const target = !this.rack.input_bypass;
      for (const s of stages) (this.rack[s.key] as boolean) = target;
      await updateRackParams(this.rack);
      this.renderRack(el);
    };
    document.getElementById('rkExport')!.onclick = async () => {
      const json = await exportRackJson();
      await navigator.clipboard?.writeText(json).catch(() => {});
      alert('FX Rack JSON copied:\n' + json);
    };
    document.getElementById('rkImport')!.onclick = async () => {
      const json = prompt('Paste FX Rack JSON:');
      if (!json) return;
      try {
        this.rack = await importRackJson(json);
        this.renderRack(el);
      } catch (e) {
        alert('Invalid Rack JSON: ' + e);
      }
    };

    el.querySelectorAll<HTMLInputElement>('.bypToggle, .rackBool').forEach((chk) => {
      chk.onchange = async () => {
        (this.rack[chk.dataset.key as keyof RackParams] as boolean) = chk.checked;
        await updateRackParams(this.rack);
        this.renderRack(el);
      };
    });

    el.querySelectorAll<HTMLInputElement>('.rackSlider').forEach((sl) => {
      sl.oninput = async () => {
        this.haptic();
        const k = sl.dataset.key as keyof RackParams;
        (this.rack[k] as number) = Number(sl.value);
        const valEl = document.getElementById(`val_${k}`);
        if (valEl) valEl.textContent = `${sl.value}${sl.dataset.unit || ''}`;
        await updateRackParams(this.rack);
      };
    });
  }

  private toggle(label: string, key: keyof RackParams) {
    const val = Boolean(this.rack[key]);
    return `<label style="display:flex;align-items:center;gap:8px;font-size:11px;color:#ddd;margin:6px 0"><input class="rackBool" type="checkbox" data-key="${key}" ${val ? 'checked' : ''}/> ${label}</label>`;
  }

  private slider(label: string, key: keyof RackParams, min: number, max: number, step: number, unit: string) {
    const val = this.rack[key];
    return `
      <div style="margin:6px 0">
        <div style="display:flex;justify-content:space-between;font-size:10.5px;color:#ccc">
          <span>${label}</span><span id="val_${key}" style="color:var(--accent);font-weight:800">${val}${unit}</span>
        </div>
        <input class="rackSlider" type="range" data-key="${key}" data-unit="${unit}" min="${min}" max="${max}" step="${step}" value="${val}" />
      </div>
    `;
  }

  private renderVisualizer(el: HTMLElement) {
    el.innerHTML = `
      <div class="glass-card" style="padding:18px">
        <div style="font-size:11px;font-weight:800;color:var(--accent);margin-bottom:8px">60 FPS OSCILLOSCOPE + SPECTRUM (RED = CLIP)</div>
        <canvas id="scopeCanvas" style="width:100%;height:240px;display:block"></canvas>
      </div>
    `;
  }

  private renderPresets(el: HTMLElement) {
    el.innerHTML = `
      <div class="glass-card" style="padding:16px">
        <div style="font-size:11px;font-weight:800;color:var(--accent);margin-bottom:10px">BUILT-IN DESTRUCTION PRESETS</div>
        <div style="display:grid;grid-template-columns:1fr 1fr;gap:10px">
          ${this.presetNames.map((n, i) => `<button class="btn presetBtn ${this.activePreset === n ? 'active-preset' : ''}" data-idx="${i}" data-name="${n}">${n}</button>`).join('')}
        </div>
      </div>
      <div class="glass-card" style="padding:16px">
        <div style="font-size:11px;font-weight:800;color:var(--accent);margin-bottom:8px">CUSTOM PROFILE PRESETS</div>
        <div style="display:flex;gap:8px;margin-bottom:10px">
          <input id="cpName" placeholder="Preset name..." style="flex:1;padding:9px;border-radius:10px;background:#0d131f;border:1px solid #33ffffff;color:#fff" />
          <button id="cpSave" class="btn primary">SAVE</button>
        </div>
        <div style="display:grid;grid-template-columns:1fr 1fr;gap:8px">
          ${this.customPresets.map((cp, i) => `<button class="btn cpLoad" data-i="${i}">${cp.name}</button>`).join('') || '<div style="font-size:11px;color:#888">No custom presets saved yet.</div>'}
        </div>
      </div>
    `;

    el.querySelectorAll<HTMLButtonElement>('.presetBtn').forEach((b) => {
      b.onclick = async () => {
        this.haptic();
        const startBad = this.rack.badness;
        this.activePreset = b.dataset.name || 'Destroyed';
        const nextRack = await applyPreset(Number(b.dataset.idx));
        const endBad = nextRack.badness;
        const t0 = performance.now();
        const step = (now: number) => {
          const u = Math.min(1, (now - t0) / 240);
          const ease = 1 - Math.pow(1 - u, 3);
          this.rack.badness = startBad + (endBad - startBad) * ease;
          if (u < 1) requestAnimationFrame(step);
          else { this.rack = nextRack; this.renderPresets(el); }
        };
        requestAnimationFrame(step);
      };
    });

    document.getElementById('cpSave')!.onclick = async () => {
      const name = (document.getElementById('cpName') as HTMLInputElement).value.trim();
      if (!name) return;
      this.customPresets = await saveCustomPreset(name);
      this.renderPresets(el);
    };

    el.querySelectorAll<HTMLButtonElement>('.cpLoad').forEach((b) => {
      b.onclick = async () => {
        const cp = this.customPresets[Number(b.dataset.i)];
        if (cp) {
          this.rack = { ...cp.params };
          await updateRackParams(this.rack);
          this.activePreset = cp.name;
          this.renderPresets(el);
        }
      };
    });
  }

  private renderDiscord(el: HTMLElement) {
    const wasmOk = Boolean(this.wasmB64 && this.workletJs);
    el.innerHTML = `
      <div class="glass-card active-fx" style="padding:16px">
        <div style="font-size:11px;color:var(--accent);font-weight:800;margin-bottom:4px">NO-ROOT BUILT-IN DISCORD BRIDGE</div>
        <h3 style="margin:0 0 6px">16-Checkpoint Mic Hook + Path B Fallback</h3>
        <p style="font-size:11.5px;color:#cbd5e1;line-height:1.45;margin:0 0 8px">
          Effects apply <strong>only inside Built-in Discord WebView</strong> or <strong>Path C (PC UDP Relay)</strong>. The standalone Discord Android app cannot be hooked without root.
        </p>
        <div style="margin-bottom:10px;border-color:${wasmOk ? '#22c55e' : '#ff453a'}" class="badge">
          ${wasmOk ? '✓ WASM + PCM WORKLET READY' : '✕ WASM / WORKLET MISSING FROM BUNDLE'}
        </div>

        <label style="display:block;font-size:10px;color:#aaa;font-weight:800;margin-top:4px">MIC ENGINE</label>
        <select id="dcEngine" style="width:100%;padding:8px;margin:4px 0 8px;border-radius:10px;background:#0d131f;border:1px solid #33ffffff;color:#fff">
          <option value="auto" ${this.settings.mic_engine === 'auto' ? 'selected' : ''}>Auto (Tiers 1-4 WASM -> Path B Native Feed fallback)</option>
          <option value="wasm" ${this.settings.mic_engine === 'wasm' ? 'selected' : ''}>WASM in page only</option>
          <option value="native_feed" ${this.settings.mic_engine === 'native_feed' ? 'selected' : ''}>Path B: Native Rust Oboe DSP -> PCM feed</option>
        </select>

        <label style="display:block;font-size:10px;color:#aaa;font-weight:800">ECHO CANCEL (AEC)</label>
        <select id="dcAecMode" style="width:100%;padding:8px;margin:4px 0 8px;border-radius:10px;background:#0d131f;border:1px solid #33ffffff;color:#fff">
          <option value="auto" ${this.settings.discord_aec_mode === 'auto' ? 'selected' : ''}>Auto (OFF on headphones for loudest FX, ON on speaker)</option>
          <option value="on" ${this.settings.discord_aec_mode === 'on' ? 'selected' : ''}>Always ON</option>
          <option value="off" ${this.settings.discord_aec_mode === 'off' ? 'selected' : ''}>Always OFF (Maximum aggression)</option>
        </select>

        <label style="display:flex;gap:8px;align-items:center;margin:6px 0;font-size:11.5px"><input id="dcBtMic" type="checkbox" ${this.settings.force_phone_mic_with_bt ? 'checked' : ''} /> Keep phone mic even with Bluetooth</label>
        <label style="display:flex;gap:8px;align-items:center;margin:6px 0;font-size:11.5px"><input id="dcPip" type="checkbox" ${this.settings.pip_in_call ? 'checked' : ''} /> Picture-in-Picture while in call</label>
        <label style="display:flex;gap:8px;align-items:center;margin:6px 0;font-size:11.5px"><input id="dcAllowClean" type="checkbox" ${this.settings.allow_clean_on_fail ? 'checked' : ''} /> Allow clean mic if FX fails (OFF = mute on failure)</label>
        <label style="display:flex;gap:8px;align-items:center;margin:6px 0 10px;font-size:11.5px;color:#ff9f0a"><input id="dcForceWasmFail" type="checkbox" ${this.settings.force_wasm_fail_debug ? 'checked' : ''} /> Force WASM fail (debug Path B fallback)</label>

        <button id="launchDc" class="btn primary" style="width:100%;margin-bottom:8px" ${wasmOk ? '' : 'disabled'}>
          ${wasmOk ? 'OPEN BUILT-IN DISCORD ▶' : 'CANNOT LAUNCH WITHOUT WORKLET'}
        </button>
        <div style="display:grid;grid-template-columns:1fr 1fr;gap:8px">
          <button id="selfTestBtn" class="btn" style="font-size:11px;padding:10px">🧪 MIC SELF-TEST</button>
          <button id="replayTutBtn" class="btn" style="font-size:11px;padding:10px">▶ WATCH TUTORIAL</button>
        </div>
      </div>

      <div class="glass-card" style="padding:14px">
        <div style="font-size:11px;font-weight:900;color:var(--accent);margin-bottom:6px">REQUIRED DISCORD VOICE & VIDEO SETTINGS</div>
        <div style="font-size:11px;line-height:1.5;color:#cbd5e1">
          Inside Discord -> User Settings -> Voice & Video:<br/>
          • Noise Suppression: <strong>None</strong> (disable Krisp)<br/>
          • Echo Cancellation: <strong>OFF</strong> · Auto Gain Control: <strong>OFF</strong><br/>
          • Auto Input Sensitivity: <strong>OFF</strong> & slider <strong>all the way LEFT</strong><br/>
          • Self-test rule: Self-test OK + Discord fails = Discord settings/CSP/dead-track; Self-test fails = platform/mic HAL.
        </div>
      </div>
    `;

    const bindSave = () => {
      this.settings.mic_engine = (document.getElementById('dcEngine') as HTMLSelectElement).value as AppSettings['mic_engine'];
      this.settings.discord_aec_mode = (document.getElementById('dcAecMode') as HTMLSelectElement).value as AppSettings['discord_aec_mode'];
      this.settings.force_phone_mic_with_bt = (document.getElementById('dcBtMic') as HTMLInputElement).checked;
      this.settings.pip_in_call = (document.getElementById('dcPip') as HTMLInputElement).checked;
      this.settings.allow_clean_on_fail = (document.getElementById('dcAllowClean') as HTMLInputElement).checked;
      this.settings.force_wasm_fail_debug = (document.getElementById('dcForceWasmFail') as HTMLInputElement).checked;
      return saveSettings(this.settings).then((s) => { this.settings = s; });
    };

    ['dcEngine', 'dcAecMode', 'dcBtMic', 'dcPip', 'dcAllowClean', 'dcForceWasmFail'].forEach((id) => {
      document.getElementById(id)!.onchange = bindSave;
    });

    document.getElementById('launchDc')!.onclick = async () => {
      if (!wasmOk) return;
      this.haptic();
      const perm = await this.ensureMicPermission(false);
      if (!perm.mic) return;
      await bindSave();
      if (!this.settings.tutorial_seen) {
        await this.startTutorial(false);
      } else {
        await this.launchDiscord();
      }
    };

    document.getElementById('selfTestBtn')!.onclick = async () => {
      this.haptic();
      const perm = await this.ensureMicPermission(false);
      if (!perm.mic) return;
      await bindSave();
      try {
        await openSelfTestWebView(this.wasmB64, this.workletJs, this.pcmWorkletJs);
      } catch (e) {
        this.statusBanner = String(e);
        this.renderMain();
      }
    };

    document.getElementById('replayTutBtn')!.onclick = async () => {
      this.haptic();
      await this.startTutorial(true);
    };
  }

  private renderProfile(el: HTMLElement) {
    el.innerHTML = `
      <div class="glass-card" style="overflow:hidden;padding:0">
        <video src="${this.profile.banner_url}" autoplay muted loop playsinline style="width:100%;height:120px;object-fit:cover"></video>
        <div style="padding:14px;display:flex;gap:12px;align-items:center;margin-top:-30px">
          <img src="${this.profile.avatar_data_url}" class="avatar-ring" style="width:64px;height:64px" />
          <div>
            <h3 style="margin:0">${this.profile.username}</h3>
            <div style="font-size:11px;color:var(--accent);font-weight:800">${this.profile.troll_title}</div>
          </div>
        </div>
        <div style="padding:0 14px 14px;display:grid;grid-template-columns:repeat(3,1fr);gap:8px;text-align:center">
          <div><div style="font-size:18px;font-weight:900">${this.profile.sessions}</div><div style="font-size:9px;color:#99a">SESSIONS</div></div>
          <div><div style="font-size:18px;font-weight:900">${this.profile.presets_used}</div><div style="font-size:9px;color:#99a">PRESETS</div></div>
          <div><div style="font-size:18px;font-weight:900">${this.profile.loudest_peak.toFixed(1)}x</div><div style="font-size:9px;color:#99a">PEAK</div></div>
        </div>
        <div style="padding:0 14px 14px;display:flex;gap:6px;flex-wrap:wrap">
          ${this.profile.badges.map((b) => `<span class="badge">${b}</span>`).join('')}
        </div>
        <div style="padding:0 14px 14px;display:grid;grid-template-columns:1fr 1fr 1fr;gap:8px">
          <button id="expProf" class="btn">EXPORT</button>
          <button id="impProf" class="btn">IMPORT</button>
          <button id="editProf" class="btn">EDIT</button>
        </div>
      </div>
    `;
    document.getElementById('expProf')!.onclick = async () => {
      const json = await exportProfileJson();
      await navigator.clipboard?.writeText(json).catch(() => {});
      alert('Profile JSON copied:\n' + json);
    };
    document.getElementById('impProf')!.onclick = async () => {
      const json = prompt('Paste Profile JSON:');
      if (!json) return;
      try {
        this.profile = await importProfileJson(json);
        this.renderProfile(el);
      } catch (e) {
        alert('Invalid profile JSON: ' + e);
      }
    };
    document.getElementById('editProf')!.onclick = () => this.renderOnboarding();
  }

  private renderSettings(el: HTMLElement) {
    const d = this.diag;
    const yn = (v?: boolean) => (v ? '<span style="color:#22c55e">YES</span>' : '<span style="color:#ff453a">NO</span>');
    const cps = d.checkpoints || [];
    el.innerHTML = `
      <div class="glass-card" style="padding:16px">
        <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:10px">
          <h3 style="margin:0">ENGINE & ROUTING SETTINGS</h3>
          <button id="closeSet" class="btn" style="padding:6px 12px">✕</button>
        </div>
        <label style="font-size:11px;color:#aaa">OUTPUT ROUTE</label>
        <select id="outMode" style="width:100%;padding:9px;margin:4px 0 4px;border-radius:10px;background:#0d131f;border:1px solid #33ffffff;color:#fff">
          <option value="discord" ${this.settings.output_mode === 'discord' ? 'selected' : ''}>Built-in Discord WebView (Safe, No Speaker)</option>
          <option value="native" ${this.settings.output_mode === 'native' ? 'selected' : ''}>Native Engine (Headphones Only Monitor)</option>
          <option value="udp" ${this.settings.output_mode === 'udp' ? 'selected' : ''}>Path C: PC UDP Relay -> MCBoysMic VB-Cable</option>
        </select>
        <div style="font-size:10.5px;color:#8fa6c2;margin-bottom:10px">Note: Only Built-in Discord WebView and PC Relay send to Discord. Official Discord app on unrooted Android cannot be hooked.</div>

        <label style="font-size:11px;color:#aaa">PC UDP RELAY TARGET (HOST:48720)</label>
        <div style="display:flex;gap:8px;margin:4px 0 8px">
          <input id="udpTarget" value="${this.settings.udp_target}" style="flex:1;padding:9px;border-radius:10px;background:#0d131f;border:1px solid #33ffffff;color:#fff" />
          <button id="discPcBtn" class="btn" style="padding:8px 12px;font-size:11px">DISCOVER PC</button>
        </div>
        <label style="font-size:11px;color:#aaa">UDP SEND MODE</label>
        <select id="udpSendMode" style="width:100%;padding:9px;margin:4px 0 10px;border-radius:10px;background:#0d131f;border:1px solid #33ffffff;color:#fff">
          <option value="raw" ${this.settings.udp_send_mode === 'raw' ? 'selected' : ''}>RAW (Let PC MCBoysMic run the exact PC DSP)</option>
          <option value="processed" ${this.settings.udp_send_mode === 'processed' ? 'selected' : ''}>Processed (Run phone DSP before streaming)</option>
        </select>

        <label style="display:flex;gap:8px;align-items:center;margin:8px 0"><input id="setMon" type="checkbox" ${this.settings.monitor_enabled ? 'checked' : ''} /> Monitor on Headphones Only (Headset: ${this.hasHeadset ? 'Plugged' : 'None'})</label>
        <label style="display:flex;gap:8px;align-items:center;margin:8px 0"><input id="setVolPtd" type="checkbox" ${this.settings.volume_push_to_destroy ? 'checked' : ''} /> Volume-Key Push-to-Destroy (Discord screen)</label>
        <div style="display:grid;grid-template-columns:1fr 1fr;gap:8px;margin-top:8px">
          <button id="saveSet" class="btn primary">SAVE SETTINGS</button>
          <button id="resetTutBtn" class="btn">RESET TUTORIAL</button>
        </div>
      </div>

      <div class="glass-card" style="padding:16px">
        <div style="font-size:11px;font-weight:800;color:var(--accent);margin-bottom:8px">3-SECOND MIC + EFFECT TEST (HEADPHONES ONLY)</div>
        <button id="micTestBtn" class="btn primary" style="width:100%" ${this.testingMic ? 'disabled' : ''}>${this.testingMic ? 'RECORDING 3s...' : 'TEST MIC & DSP (3s)'}</button>
        <div id="micTestOut" style="font-size:11.5px;color:#cbd5e1;margin-top:8px">
          ${this.micTestResult ? `Device: <strong>${this.micTestResult.device_name}</strong> (${this.micTestResult.sample_rate} Hz)<br/>In RMS: ${this.micTestResult.in_rms.toFixed(4)} · Out RMS: ${this.micTestResult.out_rms.toFixed(4)} · Out Peak: ${this.micTestResult.out_peak.toFixed(2)}x<br/>${this.micTestResult.note}` : 'Records 3s through Oboe Unprocessed -> mcboys-dsp and plays back ONLY if wired/BT headphones are plugged in.'}
        </div>
      </div>

      <div class="glass-card" style="padding:16px">
        <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:8px">
          <span style="font-size:11px;font-weight:800;color:var(--accent)">16-CHECKPOINT MIC PIPELINE</span>
          <button id="diagRefBtn" class="btn" style="padding:4px 10px;font-size:11px">REFRESH</button>
        </div>
        <div style="font-size:11px;line-height:1.55;color:#d6e3f3">
          RECORD_AUDIO: ${yn(d.record_audio_granted)} · OVERLAY: ${yn(d.overlay_granted)} · FGS: ${yn(d.fgs_running)}<br/>
          WebView: <strong>${d.webview_version || '?'}</strong> · Tier: <strong>${d.active_tier || 'none'}</strong> · AEC: <strong>${d.aec_status || 'auto'}</strong><br/>
          Input Device: <strong>${d.active_input_device || this.activeInputRoute}</strong><br/>
          In RMS: <strong>${(d.input_rms ?? 0).toFixed(4)}</strong> · Out RMS: <strong>${(d.output_rms ?? 0).toFixed(4)}</strong> · Lat: <strong>${Math.round(d.pipeline_latency_ms ?? 0)}ms</strong><br/>
          Last Error: <span style="color:#ff8a80">${d.last_error || 'none'}</span>
        </div>
        ${cps.length ? `<div style="margin-top:8px;max-height:160px;overflow:auto;font-family:monospace;font-size:10px;background:#070b12;padding:8px;border-radius:10px">
          ${cps.map((cp) => `<div style="color:${cp.state === 'OK' ? '#4ade80' : cp.state === 'FAIL' ? '#f87171' : '#94a3b8'}">${cp.id} ${cp.state === 'OK' ? '●' : cp.state === 'FAIL' ? '✕' : '○'} ${cp.title}${cp.reason ? ` (${cp.reason})` : ''}</div>`).join('')}
        </div>` : ''}
        <div style="display:grid;grid-template-columns:1fr 1fr;gap:8px;margin-top:10px">
          <button id="diagCopy" class="btn">COPY LOG</button>
          <button id="diagPerm" class="btn">APP SETTINGS</button>
        </div>
      </div>
    `;

    document.getElementById('closeSet')!.onclick = () => { this.showSettingsSheet = false; this.renderTab(); };
    document.getElementById('discPcBtn')!.onclick = async () => {
      const btn = document.getElementById('discPcBtn') as HTMLButtonElement;
      btn.textContent = 'SCANNING...';
      try {
        const found = await discoverPcRelay();
        (document.getElementById('udpTarget') as HTMLInputElement).value = found;
        this.settings.udp_target = found;
        this.statusBanner = `Found PC MCBoysMic relay at ${found}`;
      } catch (e) {
        this.statusBanner = String(e);
      } finally {
        btn.textContent = 'DISCOVER PC';
      }
    };
    document.getElementById('resetTutBtn')!.onclick = async () => {
      this.settings = await resetTutorialSeen();
      this.statusBanner = 'Tutorial flag reset — next launch of Built-in Discord will replay tutorial.';
      this.renderMain();
    };
    document.getElementById('saveSet')!.onclick = async () => {
      const nextMon = (document.getElementById('setMon') as HTMLInputElement).checked;
      if (nextMon && !this.hasHeadset) {
        alert('Plug in wired or Bluetooth headphones first. Speaker monitoring is blocked.');
      }
      this.settings.output_mode = (document.getElementById('outMode') as HTMLSelectElement).value as AppSettings['output_mode'];
      this.settings.udp_target = (document.getElementById('udpTarget') as HTMLInputElement).value;
      this.settings.udp_send_mode = (document.getElementById('udpSendMode') as HTMLSelectElement).value as 'raw' | 'processed';
      this.settings.monitor_enabled = nextMon;
      this.settings.volume_push_to_destroy = (document.getElementById('setVolPtd') as HTMLInputElement).checked;
      this.settings = await saveSettings(this.settings);
      this.showSettingsSheet = false;
      this.renderMain();
    };
    document.getElementById('micTestBtn')!.onclick = async () => {
      const perm = await this.ensureMicPermission(false);
      if (!perm.mic) return;
      this.testingMic = true;
      this.renderSettings(el);
      try {
        this.micTestResult = await runMicTest();
      } catch (err) {
        this.statusBanner = String(err);
      } finally {
        this.testingMic = false;
        this.diag = await getDiagnostics();
        this.renderSettings(el);
      }
    };
    document.getElementById('diagRefBtn')!.onclick = async () => {
      this.diag = await getDiagnostics();
      this.renderSettings(el);
    };
    document.getElementById('diagCopy')!.onclick = async () => {
      const latest = await getDiagnostics();
      const txt = JSON.stringify(latest, null, 2);
      await navigator.clipboard?.writeText(txt).catch(() => {});
      alert('Copied diagnostics JSON');
    };
    document.getElementById('diagPerm')!.onclick = () => openAppSettings();
  }
}

new McBoysApp().init();
