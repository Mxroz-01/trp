package com.mcboys.mic

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.net.Uri
import android.net.http.SslError
import android.os.*
import android.text.TextUtils
import android.util.Base64
import android.view.*
import android.webkit.*
import android.widget.*
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.lang.ref.WeakReference
import kotlin.math.roundToInt

class DiscordWebViewActivity : Activity() {
    private var webView: WebView? = null
    private lateinit var rootLayout: FrameLayout
    private lateinit var statusChip: TextView
    private lateinit var hudPanel: LinearLayout
    private lateinit var hudBody: TextView
    private lateinit var errorCard: LinearLayout
    private lateinit var errorMsgView: TextView

    private var wakeLock: PowerManager.WakeLock? = null
    private var audioManager: AudioManager? = null
    private var savedAudioMode: Int = AudioManager.MODE_NORMAL
    private var startedUrl = false
    private var waitingPermission = false
    private var zoomedOut = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        audioManager = getSystemService(AudioManager::class.java)
        savedAudioMode = audioManager?.mode ?: AudioManager.MODE_NORMAL

        rootLayout = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#FF060910")) }
        setContentView(rootLayout)

        buildHudAndErrorOverlay()
        TRPLog.onHudUpdate = { runOnUiThread { updateHudViews() } }

        if (!hasMicPermission()) {
            waitingPermission = true
            TRPLog.record("WARN", "RECORD_AUDIO missing when launching Discord WebView; requesting first")
            PermissionActivity.launch(this, wantOverlay = false)
            return
        }
        initDiscordWebView()
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun onResume() {
        super.onResume()
        audioManager?.mode = AudioManager.MODE_IN_COMMUNICATION
        if (waitingPermission) {
            waitingPermission = false
            if (hasMicPermission()) {
                initDiscordWebView()
            } else {
                showErrorCard("Microphone permission is required for Discord voice capture. Tap Retry or Open Settings.")
            }
        }
    }

    override fun onPause() {
        CookieManager.getInstance().flush()
        audioManager?.mode = savedAudioMode
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        if (!McBoysOverlayService.isRunning) {
            releaseWakeLock()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun initDiscordWebView() {
        if (startedUrl) return
        startedUrl = true

        McBoysBridge.startCallService(this)

        val wv = WebView(this)
        val defUa = WebSettings.getDefaultUserAgent(this)
        val chromeVer = Regex("Chrome/([\\d.]+)").find(defUa)?.groupValues?.get(1) ?: "130.0.0.0"
        val desktopUa = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$chromeVer Safari/537.36"
        TRPLog.userAgent = desktopUa
        TRPLog.webViewVersion = WebViewCompat.getCurrentWebViewPackage(this)?.versionName ?: chromeVer

        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            WebView.setWebContentsDebuggingEnabled(true)
        }

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(true)
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString = desktopUa
        }

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(wv, true)
        }

        val hookJs = buildHookJs()
        val bridgeObj = object {
            @JavascriptInterface fun log(level: String, msg: String) = TRPLog.record(level, msg)
            @JavascriptInterface fun reportState(hookOk: Boolean, gums: Int, ctxState: String, wasmOk: Boolean, workletOk: Boolean, inRms: Float, outRms: Float, err: String) {
                TRPLog.hookInjected = hookOk
                TRPLog.gumCount = gums
                TRPLog.audioCtxState = ctxState
                TRPLog.wasmReady = wasmOk
                TRPLog.workletReady = workletOk
                TRPLog.inputRms = inRms
                TRPLog.outputRms = outRms
                if (err.isNotEmpty()) TRPLog.lastError = err
                try { McBoysBridge.nativeDiscordAudioEvent(inRms, outRms, wasmOk && workletOk, err) } catch (_: Throwable) {}
                runOnUiThread { updateHudViews() }
            }
            @JavascriptInterface fun setCallWakeLock(active: Boolean) {
                runOnUiThread {
                    if (active) acquireWakeLock() else releaseWakeLock()
                }
            }
            @JavascriptInterface fun getWorkletJsBase64(): String =
                Base64.encodeToString(readWorkletJs().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        }
        wv.addJavascriptInterface(bridgeObj, "TRPLogBridge")

        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            try {
                WebViewCompat.addDocumentStartJavaScript(
                    wv,
                    hookJs,
                    setOf("https://discord.com", "https://*.discord.com", "https://discordapp.com", "https://*.discordapp.com")
                )
                TRPLog.record("INFO", "Registered DOCUMENT_START_SCRIPT hook")
            } catch (t: Throwable) {
                TRPLog.record("WARN", "addDocumentStartJavaScript failed: ${t.message}")
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                if (!hasMicPermission()) {
                    TRPLog.record("ERROR", "WebView requested mic permission before Android RECORD_AUDIO grant")
                    request.deny()
                    return
                }
                val wanted = request.resources.filter {
                    it == PermissionRequest.RESOURCE_AUDIO_CAPTURE || it == PermissionRequest.RESOURCE_VIDEO_CAPTURE
                }
                if (wanted.isNotEmpty()) {
                    TRPLog.record("INFO", "WebChromeClient granted: ${wanted.joinToString()}")
                    request.grant(wanted.toTypedArray())
                } else {
                    request.deny()
                }
            }

            override fun onConsoleMessage(cm: ConsoleMessage): Boolean {
                val lvl = when (cm.messageLevel()) {
                    ConsoleMessage.MessageLevel.ERROR -> "ERROR"
                    ConsoleMessage.MessageLevel.WARNING -> "WARN"
                    else -> "INFO"
                }
                if (cm.message().contains("TRP") || cm.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    TRPLog.record(lvl, "WV(${cm.lineNumber()}): ${cm.message()}")
                }
                return super.onConsoleMessage(cm)
            }

            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
                return openPopupWebViewDialog(desktopUa, resultMsg)
            }
        }

        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val urlStr = request.url.toString()
                if (urlStr.startsWith("https://discord.com/__trp/worklet.js")) {
                    val bytes = readWorkletJs().toByteArray(Charsets.UTF_8)
                    return WebResourceResponse("application/javascript", "utf-8", 200, "OK",
                        mapOf("Access-Control-Allow-Origin" to "*"), ByteArrayInputStream(bytes))
                }
                if (urlStr.startsWith("https://discord.com/__trp/dsp.wasm")) {
                    val wasmBytes = readWasmBytes() ?: return super.shouldInterceptRequest(view, request)
                    return WebResourceResponse("application/wasm", null, 200, "OK",
                        mapOf("Access-Control-Allow-Origin" to "*"), ByteArrayInputStream(wasmBytes))
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val host = request.url.host?.lowercase() ?: return false
                val stayInApp = host == "discord.com" || host.endsWith(".discord.com") ||
                    host == "discordapp.com" || host.endsWith(".discordapp.com") ||
                    host == "discord.gg" || host.endsWith(".discordapp.net") ||
                    host.endsWith(".discord.media") || host == "hcaptcha.com" || host.endsWith(".hcaptcha.com") ||
                    host.endsWith(".gstatic.com") || host.contains("recaptcha.net") || host.contains("cloudflare.com")
                if (!stayInApp && (request.url.scheme == "http" || request.url.scheme == "https")) {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, request.url))
                    } catch (_: Throwable) {}
                    return true
                }
                return false
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                errorCard.visibility = View.GONE
                view.evaluateJavascript(buildHookJs(), null)
                super.onPageStarted(view, url, favicon)
            }

            override fun onPageFinished(view: WebView, url: String) {
                CookieManager.getInstance().flush()
                super.onPageFinished(view, url)
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) {
                    val msg = "Load error ${error.errorCode}: ${error.description} (${request.url})"
                    TRPLog.record("ERROR", msg)
                    showErrorCard(msg)
                }
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                if (request.isForMainFrame && errorResponse.statusCode >= 400) {
                    val msg = "HTTP ${errorResponse.statusCode}: ${request.url}"
                    TRPLog.record("ERROR", msg)
                    showErrorCard(msg)
                }
            }

            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                val msg = "SSL error ${error.primaryError} on ${error.url}"
                TRPLog.record("ERROR", msg)
                handler.cancel()
                showErrorCard(msg)
            }
        }

        webView = wv
        McBoysBridge.activeDiscordWebView = WeakReference(wv)
        rootLayout.addView(wv, 0, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        wv.loadUrl("https://discord.com/app")
        updateHudViews()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun openPopupWebViewDialog(ua: String, resultMsg: Message): Boolean {
        val dlg = Dialog(this, android.R.style.Theme_DeviceDefault_NoActionBar)
        val box = FrameLayout(this)
        val childWv = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.userAgentString = ua
            settings.setSupportMultipleWindows(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            webChromeClient = object : WebChromeClient() {
                override fun onCloseWindow(window: WebView?) {
                    dlg.dismiss()
                    window?.destroy()
                }
            }
            webViewClient = WebViewClient()
        }
        val close = Button(this).apply {
            text = "✕"
            setOnClickListener { dlg.dismiss(); childWv.destroy() }
        }
        box.addView(childWv, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        box.addView(close, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END))
        dlg.setContentView(box)
        dlg.show()
        val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
        transport.webView = childWv
        resultMsg.sendToTarget()
        return true
    }

    private fun readWorkletJs(): String {
        return try {
            assets.open("worklet/mcboys-worklet.js").bufferedReader().use { it.readText() }
        } catch (_: Throwable) {
            TRPLog.workletCode
        }
    }

    private fun readWasmBytes(): ByteArray? {
        return try {
            assets.open("worklet/mcboys_dsp.wasm").use { it.readBytes() }
        } catch (_: Throwable) {
            val b64 = McBoysBridge.cachedWasmB64
            if (b64.isNotBlank()) Base64.decode(b64, Base64.DEFAULT) else null
        }
    }

    private fun buildHookJs(): String {
        val params = McBoysBridge.cachedParamsJson.ifBlank { "{}" }
        val aec = McBoysBridge.discordAecEnabled
        val prefLabel = JSONObject.quote(McBoysBridge.preferredMicLabel)
        return """
          (function(){
            window.__trpAecEnabled = $aec;
            window.__trpPreferredMic = $prefLabel;
            window.__mcboysParams = $params;
            window.__mcboysUpdateParams = function(s){
              try { window.__mcboysParams = JSON.parse(s); } catch(_){}
              if (window.__trpAudio && window.__trpAudio.node) {
                window.__trpAudio.node.port.postMessage({ type: 'params', params: window.__mcboysParams });
              }
            };
            window.__trpSetAec = function(v){ window.__trpAecEnabled = !!v; };
            if (window.__mcboysInjected) return;
            window.__mcboysInjected = true;

            const S = window.__trpAudio = {
              ctx: null, node: null, dst: null, src: null, rawStream: null,
              gums: 0, wasmReady: false, workletReady: false, inRms: 0, outRms: 0, lastErr: ''
            };
            const report = () => {
              if (window.TRPLogBridge) {
                window.TRPLogBridge.reportState(true, S.gums, S.ctx ? S.ctx.state : 'none', S.wasmReady, S.workletReady, S.inRms, S.outRms, S.lastErr || '');
              }
            };
            const fail = (msg) => {
              S.lastErr = String(msg);
              console.error('TRP FX FAILED:', S.lastErr);
              if (window.TRPLogBridge) window.TRPLogBridge.log('ERROR', S.lastErr);
              report();
            };
            report();

            if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
              fail('navigator.mediaDevices.getUserMedia unavailable');
              return;
            }
            const origGUM = navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);

            async function ensureGraph() {
              if (!S.ctx) {
                S.ctx = new AudioContext({ latencyHint: 'interactive', sampleRate: 48000 });
                S.ctx.onstatechange = () => report();
              }
              if (S.ctx.state !== 'running') await S.ctx.resume();
              if (!S.node) {
                try {
                  await S.ctx.audioWorklet.addModule('https://discord.com/__trp/worklet.js');
                } catch (e1) {
                  if (window.TRPLogBridge) {
                    const b64 = window.TRPLogBridge.getWorkletJsBase64();
                    if (b64) {
                      await S.ctx.audioWorklet.addModule('data:application/javascript;base64,' + b64);
                    } else throw e1;
                  } else throw e1;
                }
                const resp = await fetch('https://discord.com/__trp/dsp.wasm');
                if (!resp.ok) throw new Error('WASM HTTP ' + resp.status);
                const wasmBuf = await resp.arrayBuffer();
                S.node = new AudioWorkletNode(S.ctx, 'mcboys-dsp', { numberOfInputs: 1, numberOfOutputs: 1, outputChannelCount: [1] });
                S.dst = S.ctx.createMediaStreamDestination();
                // Safety assertion: worklet ONLY feeds MediaStreamDestination, NEVER speaker ctx.destination!
                S.node.connect(S.dst);
                await new Promise((resolve, reject) => {
                  const timer = setTimeout(() => reject(new Error('Worklet init timeout')), 4000);
                  S.node.port.onmessage = (ev) => {
                    const m = ev.data || {};
                    if (m.type === 'ready') {
                      clearTimeout(timer); S.wasmReady = true; S.workletReady = true; report(); resolve();
                    } else if (m.type === 'telemetry') {
                      S.inRms = m.inRms || 0; S.outRms = m.outRms || 0; report();
                    } else if (m.type === 'error') {
                      clearTimeout(timer); fail(m.reason || 'Worklet error'); reject(new Error(m.reason));
                    }
                  };
                  S.node.port.postMessage({ type: 'init', wasmBytes: wasmBuf });
                  S.node.port.postMessage({ type: 'params', params: window.__mcboysParams });
                });
              } else {
                S.node.port.postMessage({ type: 'params', params: window.__mcboysParams });
              }
            }

            navigator.mediaDevices.getUserMedia = async function(constraints) {
              S.gums += 1;
              if (!constraints || !constraints.audio) {
                report();
                return origGUM(constraints);
              }
              const nextC = Object.assign({}, constraints);
              const ac = typeof constraints.audio === 'object' ? Object.assign({}, constraints.audio) : {};
              ac.echoCancellation = !!window.__trpAecEnabled;
              ac.noiseSuppression = false;
              ac.autoGainControl = false;
              nextC.audio = ac;

              const raw = await origGUM(nextC);
              try {
                await ensureGraph();
                if (S.src) { try { S.src.disconnect(); } catch(_){} }
                if (S.rawStream) { S.rawStream.getAudioTracks().forEach(t => { try { t.stop(); } catch(_){} }); }
                S.rawStream = raw;
                S.src = S.ctx.createMediaStreamSource(raw);
                S.src.connect(S.node);
                if (window.TRPLogBridge) window.TRPLogBridge.setCallWakeLock(true);

                const out = new MediaStream();
                S.dst.stream.getAudioTracks().forEach((tr) => {
                  const origStop = tr.stop.bind(tr);
                  tr.stop = () => {
                    try { raw.getAudioTracks().forEach(rt => rt.stop()); } catch(_){}
                    try { if (S.src) S.src.disconnect(); } catch(_){}
                    if (window.TRPLogBridge) window.TRPLogBridge.setCallWakeLock(false);
                    origStop();
                  };
                  out.addTrack(tr);
                });
                raw.getVideoTracks().forEach(vt => out.addTrack(vt));
                S.lastErr = '';
                report();
                return out;
              } catch (err) {
                fail(err && err.message ? err.message : String(err));
                return raw;
              }
            };
          })();
        """.trimIndent()
    }

    private fun buildHudAndErrorOverlay() {
        val dm = resources.displayMetrics
        val dp = dm.density
        fun d(v: Int) = (v * dp).roundToInt()

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, d(28), d(10), 0)
        }

        val helpBtn = Button(this).apply {
            text = "?"
            setTextColor(Color.WHITE)
            background = pillBg("#CC0B1018", "#55FFFFFF")
            contentDescription = "Login help, QR tip, zoom toggle, and clear session"
            setOnClickListener { showLoginHelpDialog() }
        }
        val ovBtn = Button(this).apply {
            text = "BUBBLE"
            setTextColor(Color.WHITE)
            background = pillBg("#CC0B1018", "#FF4DB8FF")
            contentDescription = "Open floating FX bubble"
            setOnClickListener { McBoysBridge.startOverlay(this@DiscordWebViewActivity, McBoysBridge.cachedParamsJson) }
        }
        statusChip = TextView(this).apply {
            text = "✦·₊ 𝑻𝑹𝑷 · WAIT"
            setTextColor(Color.WHITE)
            textSize = 12f
            setPadding(d(12), d(8), d(12), d(8))
            background = pillBg("#CC0B1018", "#FF4DB8FF")
            contentDescription = "Toggle diagnostics HUD"
            setOnClickListener {
                hudPanel.visibility = if (hudPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                updateHudViews()
            }
        }
        bar.addView(helpBtn, LinearLayout.LayoutParams(d(48), d(44)).apply { rightMargin = d(6) })
        bar.addView(ovBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, d(44)).apply { rightMargin = d(6) })
        bar.addView(statusChip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        rootLayout.addView(bar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END))

        hudPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(d(14), d(12), d(14), d(12))
            background = pillBg("#EB0B1018", "#554DB8FF", 18f)
        }
        hudBody = TextView(this).apply {
            setTextColor(Color.parseColor("#FFEAF2FF"))
            textSize = 12f
        }
        val copyBtn = Button(this).apply {
            text = "Copy Diagnostics Log"
            isAllCaps = false
            setOnClickListener { copyDiagnosticsToClipboard() }
        }
        hudPanel.addView(hudBody)
        hudPanel.addView(copyBtn)
        rootLayout.addView(hudPanel, FrameLayout.LayoutParams((310 * dp).roundToInt(), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
            topMargin = d(80); rightMargin = d(10)
        })

        errorCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(d(18), d(18), d(18), d(18))
            background = pillBg("#F21A0B0E", "#FFFF3B30", 20f)
        }
        errorMsgView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
        }
        val errRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, d(10), 0, 0) }
        val retryBtn = Button(this).apply {
            text = "Retry"
            setOnClickListener {
                errorCard.visibility = View.GONE
                if (!hasMicPermission()) PermissionActivity.launch(this@DiscordWebViewActivity, false)
                else if (webView == null) initDiscordWebView() else webView?.reload()
            }
        }
        val setBtn = Button(this).apply {
            text = "Settings"
            setOnClickListener { PermissionActivity.openAppSettings(this@DiscordWebViewActivity) }
        }
        val logBtn = Button(this).apply {
            text = "Copy Log"
            setOnClickListener { copyDiagnosticsToClipboard() }
        }
        errRow.addView(retryBtn)
        errRow.addView(setBtn)
        errRow.addView(logBtn)
        errorCard.addView(errorMsgView)
        errorCard.addView(errRow)
        rootLayout.addView(errorCard, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply {
            leftMargin = d(18); rightMargin = d(18)
        })
    }

    private fun showErrorCard(msg: String) {
        errorMsgView.text = "Discord Error:\n$msg"
        errorCard.visibility = View.VISIBLE
    }

    private fun updateHudViews() {
        val err = TRPLog.lastError
        val failed = err.isNotBlank() && !TRPLog.workletReady
        when {
            failed -> {
                statusChip.text = "FX FAILED: ${err.take(26)}"
                statusChip.background = pillBg("#CC600C0C", "#FFFF3B30")
            }
            TRPLog.wasmReady && TRPLog.workletReady -> {
                statusChip.text = "✦·₊ 𝑻𝑹𝑷 · LIVE"
                statusChip.background = pillBg("#CC082618", "#FF22C55E")
            }
            else -> {
                statusChip.text = "✦·₊ 𝑻𝑹𝑷 · HOOK"
                statusChip.background = pillBg("#CC0B1018", "#FF4DB8FF")
            }
        }

        if (hudPanel.visibility == View.VISIBLE) {
            hudBody.text = """
                RECORD_AUDIO: ${hasMicPermission()}  FGS: ${McBoysOverlayService.isRunning}
                WebView: ${TRPLog.webViewVersion}
                Hook: ${TRPLog.hookInjected}  GUM calls: ${TRPLog.gumCount}
                AudioCtx: ${TRPLog.audioCtxState}
                WASM: ${TRPLog.wasmReady}  Worklet: ${TRPLog.workletReady}
                In RMS: ${"%.3f".format(TRPLog.inputRms)}  Out RMS: ${"%.3f".format(TRPLog.outputRms)}
                AEC: ${McBoysBridge.discordAecEnabled}  (Headphones recommended)
                LastErr: ${TRPLog.lastError.ifBlank { "none" }}
            """.trimIndent()
        }
    }

    private fun showLoginHelpDialog() {
        val opts = arrayOf(
            "QR Login (Fastest — scan from another phone's Discord app)",
            "Email + Password + 2FA (complete captcha inside popup)",
            "Toggle Viewport Zoom (${if (zoomedOut) "Zoom In" else "Fit Screen"})",
            "Reload Discord Page",
            "Clear Discord Cookies & Session Data"
        )
        AlertDialog.Builder(this)
            .setTitle("Discord Login & Viewport Help")
            .setItems(opts) { _, which ->
                when (which) {
                    0, 1 -> Toast.makeText(this, "Use the QR code or Email box directly inside Discord. Complete captcha popups normally.", Toast.LENGTH_LONG).show()
                    2 -> {
                        zoomedOut = !zoomedOut
                        webView?.settings?.loadWithOverviewMode = zoomedOut
                        webView?.setInitialScale(if (zoomedOut) 0 else 100)
                        webView?.reload()
                    }
                    3 -> webView?.reload()
                    4 -> {
                        CookieManager.getInstance().removeAllCookies(null)
                        CookieManager.getInstance().flush()
                        WebStorage.getInstance().deleteAllData()
                        webView?.clearCache(true)
                        webView?.loadUrl("https://discord.com/login")
                    }
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun copyDiagnosticsToClipboard() {
        val txt = TRPLog.snapshotJson(this)
        val cm = getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText("TRP Diagnostics", txt))
        Toast.makeText(this, "Diagnostics JSON copied", Toast.LENGTH_SHORT).show()
    }

    private fun pillBg(fillHex: String, strokeHex: String, radiusDp: Float = 20f): GradientDrawable {
        val d = resources.displayMetrics.density
        return GradientDrawable().apply {
            cornerRadius = radiusDp * d
            setColor(Color.parseColor(fillHex))
            setStroke((1.5f * d).roundToInt(), Color.parseColor(strokeHex))
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mcboys:discord_call").apply { acquire(3600_000L) }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) try { it.release() } catch (_: Throwable) {} }
        wakeLock = null
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (McBoysBridge.volumePushToDestroyEnabled && (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP)) {
            if (event?.repeatCount == 0) {
                try { McBoysBridge.nativePushToDestroy(true) } catch (_: Throwable) {}
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (McBoysBridge.volumePushToDestroyEnabled && (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP)) {
            try { McBoysBridge.nativePushToDestroy(false) } catch (_: Throwable) {}
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val wv = webView
        if (wv != null && wv.canGoBack()) wv.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        TRPLog.onHudUpdate = null
        releaseWakeLock()
        audioManager?.mode = savedAudioMode
        CookieManager.getInstance().flush()
        try { McBoysBridge.stopCallService(this) } catch (_: Throwable) {}
        try { McBoysBridge.nativeDiscordClosed() } catch (_: Throwable) {}
        webView?.let { wv ->
            wv.stopLoading()
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.destroy()
        }
        webView = null
        McBoysBridge.activeDiscordWebView = null
        super.onDestroy()
    }
}
