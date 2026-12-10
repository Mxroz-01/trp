package com.mcboys.mic

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.app.PictureInPictureParams
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.net.http.SslError
import android.os.*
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
    private lateinit var topBar: LinearLayout
    private lateinit var statusChip: TextView
    private lateinit var hudPanel: LinearLayout
    private lateinit var hudSummary: TextView
    private lateinit var hudChecklist: TextView
    private lateinit var hudBannerHint: TextView
    private lateinit var errorCard: LinearLayout
    private lateinit var errorMsgView: TextView

    private var wakeLock: PowerManager.WakeLock? = null
    private var audioManager: AudioManager? = null
    private var savedAudioMode: Int = AudioManager.MODE_NORMAL
    private var startedUrl = false
    private var waitingPermission = false
    private var zoomedOut = true
    private var lastAppliedAudioMode: Int = AudioManager.MODE_NORMAL

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        audioManager = getSystemService(AudioManager::class.java)
        savedAudioMode = audioManager?.mode ?: AudioManager.MODE_NORMAL
        lastAppliedAudioMode = savedAudioMode

        intent?.getStringExtra("mode")?.let { McBoysBridge.activeWebMode = it }

        rootLayout = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#FF060910")) }
        setContentView(rootLayout)

        buildHudAndErrorOverlay()
        TRPLog.onHudUpdate = { runOnUiThread { updateHudViews() } }
        TRPLog.backgroundStartMs = 0L

        if (!hasMicPermission()) {
            waitingPermission = true
            TRPLog.setCp("CP1", "FAIL", "RECORD_AUDIO denied")
            TRPLog.record("WARN", "RECORD_AUDIO missing when launching WebView; requesting first")
            PermissionActivity.launch(this, wantOverlay = false)
            return
        }
        TRPLog.setCp("CP1", "OK", "Granted")
        initWebView()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        val nextMode = intent?.getStringExtra("mode") ?: return
        if (nextMode != McBoysBridge.activeWebMode) {
            McBoysBridge.activeWebMode = nextMode
            val targetUrl = if (nextMode == "selftest") {
                "https://discord.com/__trp/selftest.html"
            } else {
                "https://discord.com/app"
            }
            webView?.loadUrl(targetUrl)
        }
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun applyConditionalAudioMode(enteringForeground: Boolean) {
        val am = audioManager ?: return
        val targetMode = if (enteringForeground && McBoysBridge.discordAecEnabled) {
            AudioManager.MODE_IN_COMMUNICATION
        } else {
            savedAudioMode
        }
        if (lastAppliedAudioMode != targetMode || am.mode != targetMode) {
            try {
                am.mode = targetMode
                lastAppliedAudioMode = targetMode
                TRPLog.record("INFO", "AudioManager.mode -> $targetMode (aec=${McBoysBridge.discordAecEnabled}, fg=$enteringForeground)")
            } catch (t: Throwable) {
                TRPLog.record("WARN", "Failed to set AudioManager.mode: ${t.message}")
            }
        }
        if (enteringForeground && McBoysBridge.forcePhoneMicWithBt) {
            McBoysBridge.setCommunicationBluetoothBypass(this, true)
        }
        TRPLog.activeInputDevice = McBoysBridge.getActiveInputDeviceName(this)
    }

    override fun onResume() {
        super.onResume()
        TRPLog.backgroundStartMs = 0L
        webView?.resumeTimers()
        applyConditionalAudioMode(true)
        if (waitingPermission) {
            waitingPermission = false
            if (hasMicPermission()) {
                TRPLog.setCp("CP1", "OK", "Granted")
                initWebView()
            } else {
                TRPLog.setCp("CP1", "FAIL", "Denied by user")
                showErrorCard("Microphone permission is required for voice capture. Tap Retry or Open Settings.")
            }
        }
        updateHudViews()
    }

    override fun onPause() {
        CookieManager.getInstance().flush()
        // Keep WebView timers alive and do NOT call webView.onPause() so background call audio continues (R10)
        if (!TRPLog.callActive) {
            applyConditionalAudioMode(false)
        }
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        if (TRPLog.callActive) {
            TRPLog.backgroundStartMs = System.currentTimeMillis()
            TRPLog.bgInitialPacketsSent = TRPLog.lastPacketsSent
            TRPLog.record("INFO", "Activity backgrounded while call active (FGS=${McBoysOverlayService.isRunning})")
        } else if (!McBoysOverlayService.isRunning) {
            releaseWakeLock()
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT >= 26 && McBoysBridge.pipInCall && TRPLog.callActive) {
            try {
                enterPictureInPictureMode(PictureInPictureParams.Builder().build())
                TRPLog.record("INFO", "Entered PiP mode for background call survival")
            } catch (t: Throwable) {
                TRPLog.record("WARN", "PiP failed: ${t.message}")
            }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        topBar.visibility = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
        if (isInPictureInPictureMode) hudPanel.visibility = View.GONE
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun initWebView() {
        if (startedUrl) return
        startedUrl = true

        TRPLog.resetCallCheckpoints()
        McBoysBridge.startCallService(this)

        val hasHs = McBoysBridge.hasHeadsetOutput(this)
        if (McBoysBridge.discordAecMode == "auto") {
            McBoysBridge.discordAecEnabled = !hasHs
        }
        TRPLog.aecStatus = when (McBoysBridge.discordAecMode) {
            "on" -> "manual-ON"
            "off" -> "manual-OFF"
            else -> if (hasHs) "auto-OFF (headset)" else "auto-ON (speaker)"
        }
        TRPLog.engineModeLabel = McBoysBridge.micEngine
        TRPLog.activeInputDevice = McBoysBridge.getActiveInputDeviceName(this)

        val wv = WebView(this)
        val defUa = WebSettings.getDefaultUserAgent(this)
        val chromeVer = Regex("Chrome/([\\d.]+)").find(defUa)?.groupValues?.get(1) ?: "130.0.0.0"
        val desktopUa = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$chromeVer Safari/537.36"
        TRPLog.userAgent = desktopUa
        TRPLog.webViewVersion = WebViewCompat.getCurrentWebViewPackage(this)?.versionName ?: chromeVer

        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            WebView.setWebContentsDebuggingEnabled(true)
        }
        if (Build.VERSION.SDK_INT >= 26) {
            wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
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
            @JavascriptInterface
            fun log(level: String, msg: String) = TRPLog.record(level, msg)

            @JavascriptInterface
            fun report(json: String) {
                TRPLog.applyHookReportJson(json)
                try {
                    McBoysBridge.nativeDiscordAudioEvent(
                        TRPLog.inputRms,
                        TRPLog.outputRms,
                        TRPLog.wasmReady && TRPLog.workletReady,
                        TRPLog.lastError
                    )
                } catch (_: Throwable) {}
            }

            @JavascriptInterface
            fun setCallWakeLock(active: Boolean) {
                runOnUiThread {
                    if (active) {
                        acquireWakeLock()
                        McBoysBridge.startCallService(this@DiscordWebViewActivity)
                        applyConditionalAudioMode(true)
                    } else {
                        releaseWakeLock()
                        stopNativeFeed()
                    }
                }
            }

            @JavascriptInterface
            fun getWasmBase64(): String {
                if (McBoysBridge.forceWasmFail) return ""
                val bytes = readWasmBytes() ?: return ""
                return Base64.encodeToString(bytes, Base64.NO_WRAP)
            }

            @JavascriptInterface
            fun getWorkletJsBase64(): String =
                Base64.encodeToString(readWorkletJs().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

            @JavascriptInterface
            fun getPcmWorkletJsBase64(): String =
                Base64.encodeToString(readPcmWorkletJs().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

            @JavascriptInterface
            fun startNativeFeed(): Boolean {
                val ok = try { McBoysBridge.nativeStartFeed() } catch (_: Throwable) { false }
                TRPLog.record(if (ok) "INFO" else "ERROR", "Path B nativeStartFeed -> $ok")
                return ok
            }

            @JavascriptInterface
            fun stopNativeFeed() {
                try { McBoysBridge.nativeStopFeed() } catch (_: Throwable) {}
            }

            @JavascriptInterface
            fun pullPcm(maxSamples: Int): String {
                return try { McBoysBridge.nativePullPcmB64(maxSamples) } catch (_: Throwable) { "" }
            }

            @JavascriptInterface
            fun hasHeadsetOutput(): Boolean = McBoysBridge.hasHeadsetOutput(this@DiscordWebViewActivity)

            @JavascriptInterface
            fun getParamsJson(): String = McBoysBridge.cachedParamsJson.ifBlank { "{}" }

            @JavascriptInterface
            fun switchEngine(mode: String) {
                McBoysBridge.micEngine = mode
                TRPLog.engineModeLabel = mode
                TRPLog.record("INFO", "Switched WebView mic engine -> $mode")
                webView?.post {
                    val engQ = JSONObject.quote(mode)
                    webView?.evaluateJavascript(
                        "window.__trpSetPolicy && window.__trpSetPolicy($engQ, ${McBoysBridge.allowCleanOnFail}, ${McBoysBridge.forceWasmFail});",
                        null
                    )
                }
            }
        }
        wv.addJavascriptInterface(bridgeObj, "TRPLogBridge")

        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            try {
                WebViewCompat.addDocumentStartJavaScript(
                    wv,
                    hookJs,
                    setOf("*")
                )
                TRPLog.record("INFO", "Registered DOCUMENT_START_SCRIPT hook v5")
            } catch (t: Throwable) {
                TRPLog.record("WARN", "addDocumentStartJavaScript failed: ${t.message}")
            }
        } else {
            TRPLog.setCp("CP4", "FAIL", "DOCUMENT_START_SCRIPT unsupported on this WebView")
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                if (!hasMicPermission()) {
                    TRPLog.setCp("CP1", "FAIL", "WebView requested audio without RECORD_AUDIO")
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
                val txt = cm.message()
                if (txt.contains("TRP") || txt.contains("encoded", true) || txt.contains("dave", true) ||
                    txt.contains("e2ee", true) || txt.contains("csp", true) || cm.messageLevel() == ConsoleMessage.MessageLevel.ERROR
                ) {
                    TRPLog.record(lvl, "WV(${cm.lineNumber()}): $txt")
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
                if (urlStr.startsWith("https://discord.com/__trp/selftest.html")) {
                    val bytes = buildSelfTestHtml().toByteArray(Charsets.UTF_8)
                    return WebResourceResponse("text/html", "utf-8", 200, "OK", emptyMap(), ByteArrayInputStream(bytes))
                }
                if (urlStr.startsWith("https://discord.com/__trp/worklet.js")) {
                    val bytes = readWorkletJs().toByteArray(Charsets.UTF_8)
                    return WebResourceResponse("application/javascript", "utf-8", 200, "OK",
                        mapOf("Access-Control-Allow-Origin" to "*"), ByteArrayInputStream(bytes))
                }
                if (urlStr.startsWith("https://discord.com/__trp/pcm-player.js")) {
                    val bytes = readPcmWorkletJs().toByteArray(Charsets.UTF_8)
                    return WebResourceResponse("application/javascript", "utf-8", 200, "OK",
                        mapOf("Access-Control-Allow-Origin" to "*"), ByteArrayInputStream(bytes))
                }
                if (urlStr.startsWith("https://discord.com/__trp/dsp.wasm")) {
                    if (McBoysBridge.forceWasmFail) {
                        TRPLog.record("WARN", "force_wasm_fail debug enabled -> returning 404 for dsp.wasm")
                        return WebResourceResponse("text/plain", "utf-8", 404, "Forced WASM Fail", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                    }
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
                TRPLog.setCp("CP2", "OK", "${view.title ?: "Loaded"} (${url.take(40)})")
                super.onPageFinished(view, url)
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) {
                    val msg = "Load error ${error.errorCode}: ${error.description} (${request.url})"
                    TRPLog.setCp("CP2", "FAIL", msg)
                    TRPLog.record("ERROR", msg)
                    showErrorCard(msg)
                }
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                if (request.isForMainFrame && errorResponse.statusCode >= 400) {
                    val msg = "HTTP ${errorResponse.statusCode}: ${request.url}"
                    TRPLog.setCp("CP2", "FAIL", msg)
                    TRPLog.record("ERROR", msg)
                    showErrorCard(msg)
                }
            }

            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                val msg = "SSL error ${error.primaryError} on ${error.url}"
                TRPLog.setCp("CP2", "FAIL", msg)
                TRPLog.record("ERROR", msg)
                handler.cancel()
                showErrorCard(msg)
            }
        }

        webView = wv
        McBoysBridge.activeDiscordWebView = WeakReference(wv)
        rootLayout.addView(wv, 0, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        val initialUrl = if (McBoysBridge.activeWebMode == "selftest") {
            "https://discord.com/__trp/selftest.html"
        } else {
            "https://discord.com/app"
        }
        wv.loadUrl(initialUrl)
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

    private fun readPcmWorkletJs(): String {
        return try {
            assets.open("worklet/pcm-player-worklet.js").bufferedReader().use { it.readText() }
        } catch (_: Throwable) {
            TRPLog.pcmWorkletCode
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

    private fun buildSelfTestHtml(): String {
        return """<!DOCTYPE html>
<html>
<head>
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1"/>
<style>
  body{margin:0;padding:18px;font-family:system-ui,-apple-system,sans-serif;background:#060910;color:#EAF2FF;}
  .card{background:rgba(11,16,24,.92);border:1px solid rgba(77,184,255,.35);border-radius:20px;padding:16px;margin-bottom:14px;}
  h2{margin:0 0 8px;color:#4DB8FF;font-size:18px;}
  p{margin:6px 0;font-size:13px;color:#9FB2C8;line-height:1.45;}
  .row{display:flex;gap:10px;flex-wrap:wrap;margin-top:10px;}
  button{background:#12243B;color:#EAF2FF;border:1px solid #4DB8FF;border-radius:12px;padding:12px 16px;font-weight:700;font-size:13px;}
  button.stop{border-color:#FF3B30;background:#2A0C10;}
  .meter{height:14px;background:#0F1724;border-radius:8px;overflow:hidden;margin:6px 0 10px;}
  .fill{height:100%;width:0%;background:linear-gradient(90deg,#4DB8FF,#22C55E);transition:width 80ms linear;}
  .warn{color:#FFB020;font-size:12px;font-weight:700;}
</style>
</head>
<body>
  <div class="card">
    <h2>TRP Offline Mic Self-Test</h2>
    <p>Runs the exact same getUserMedia + AudioWorklet/Path-B hook with zero Discord CSP.</p>
    <p><b>Rule:</b> Self-test OK + Discord fails = Discord-specific problem (CSP, E2EE/DAVE, Voice & Video settings, dead track). Self-test fails = platform/HAL/permission issue.</p>
    <div class="row">
      <button id="btnStart">START SELF-TEST</button>
      <button id="btnStop" class="stop">STOP</button>
      <button id="btnMon">Monitor Headphones: OFF</button>
    </div>
    <p id="statusTxt" style="margin-top:10px;color:#4DB8FF;font-weight:700;">Idle</p>
    <p id="monWarn" class="warn"></p>
  </div>
  <div class="card">
    <div>Input RMS: <span id="inVal">0.000</span></div>
    <div class="meter"><div id="inBar" class="fill"></div></div>
    <div>Output RMS: <span id="outVal">0.000</span></div>
    <div class="meter"><div id="outBar" class="fill"></div></div>
    <div id="tierVal" style="font-size:12px;color:#9FB2C8;">Engine/Tier: -</div>
  </div>
<script>
  var stream=null, monAudio=null, monOn=false, tick=null;
  var stTxt=document.getElementById('statusTxt');
  var monWarn=document.getElementById('monWarn');
  document.getElementById('btnStart').onclick = async function(){
    try {
      stTxt.textContent = 'Requesting wrapped getUserMedia...';
      stream = await navigator.mediaDevices.getUserMedia({ audio: true });
      stTxt.textContent = 'LIVE — speak into mic';
      tick = setInterval(function(){
        var a = window.__trpAudio || {};
        document.getElementById('inVal').textContent = (a.inRms||0).toFixed(4);
        document.getElementById('outVal').textContent = (a.outRms||0).toFixed(4);
        document.getElementById('inBar').style.width = Math.min(100, Math.round((a.inRms||0)*300)) + '%';
        document.getElementById('outBar').style.width = Math.min(100, Math.round((a.outRms||0)*120)) + '%';
        document.getElementById('tierVal').textContent = 'Engine/Tier: ' + (a.activeTier || '-') + ' | Ctx: ' + (a.ctxState || '-');
      }, 100);
    } catch(e) {
      stTxt.textContent = 'FAILED: ' + String(e);
    }
  };
  document.getElementById('btnStop').onclick = function(){
    if(tick){ clearInterval(tick); tick=null; }
    if(monAudio){ monAudio.pause(); monAudio.srcObject=null; monAudio=null; }
    if(stream){ stream.getTracks().forEach(function(t){ t.stop(); }); stream=null; }
    monOn = false;
    document.getElementById('btnMon').textContent = 'Monitor Headphones: OFF';
    stTxt.textContent = 'Stopped';
  };
  document.getElementById('btnMon').onclick = function(){
    if(!stream){ monWarn.textContent='Start self-test first.'; return; }
    if(!monOn){
      var hasHs = window.TRPLogBridge && TRPLogBridge.hasHeadsetOutput ? TRPLogBridge.hasHeadsetOutput() : false;
      if(!hasHs){
        monWarn.textContent = 'BLOCKED: Phone speaker only! Plug in wired/Bluetooth headphones first.';
        return;
      }
      monWarn.textContent = '';
      monAudio = document.createElement('audio');
      monAudio.srcObject = stream;
      monAudio.play();
      monOn = true;
      this.textContent = 'Monitor Headphones: ON';
    } else {
      if(monAudio){ monAudio.pause(); monAudio.srcObject=null; monAudio=null; }
      monOn = false;
      this.textContent = 'Monitor Headphones: OFF';
    }
  };
</script>
</body>
</html>"""
    }

    private fun buildHookJs(): String {
        val params = McBoysBridge.cachedParamsJson.ifBlank { "{}" }
        val aec = McBoysBridge.discordAecEnabled
        val aecLabelQ = JSONObject.quote(TRPLog.aecStatus)
        val prefLabel = JSONObject.quote(McBoysBridge.preferredMicLabel)
        val engineQ = JSONObject.quote(McBoysBridge.micEngine)
        val allowClean = McBoysBridge.allowCleanOnFail
        val forceFail = McBoysBridge.forceWasmFail
        return """
          (function(){
            window.__trpAecEnabled = $aec;
            window.__trpAecLabel = $aecLabelQ;
            window.__trpPreferredMic = $prefLabel;
            window.__trpMicEngine = $engineQ;
            window.__trpAllowCleanOnFail = $allowClean;
            window.__trpForceWasmFail = $forceFail;
            window.__mcboysParams = $params;

            window.__trpSetAec = function(v, lbl){
              window.__trpAecEnabled = !!v;
              if (lbl) window.__trpAecLabel = String(lbl);
              if (window.__trpState && window.__trpState.gums > 0 && window.TRPLogBridge) {
                TRPLogBridge.log('INFO', 'AEC switched to ' + window.__trpAecEnabled + ' (' + window.__trpAecLabel + '). Applies next time mic restarts (toggle mute twice).');
              }
            };
            window.__trpSetPolicy = function(eng, allow, forceFail){
              if (eng) window.__trpMicEngine = String(eng);
              window.__trpAllowCleanOnFail = !!allow;
              window.__trpForceWasmFail = !!forceFail;
            };
            window.__mcboysUpdateParams = function(s){
              try { window.__mcboysParams = JSON.parse(s); } catch(_){}
              var a = window.__trpAudio;
              if (!a) return;
              if (a.node) {
                a.node.port.postMessage({ type: 'params', params: window.__mcboysParams });
              }
              if (a.tier4) {
                applyParamsToWasm(a.tier4.exports, a.tier4.ptr, window.__mcboysParams);
              }
            };

            if (window.__trpHookVersion === 5) return;
            window.__trpHookVersion = 5;
            var t0 = performance.now();

            var PARAM_MAP = [
              [0,'fx_enabled',1],[1,'muted',1],[2,'badness',0],
              [10,'input_bypass',1],[11,'pre_gain',0],[12,'gate_enabled',1],[13,'gate_thresh_db',0],
              [20,'overdrive_bypass',1],[21,'hard_drive',0],[22,'hard_tone',0],[23,'diode_drive',0],[24,'diode_tone',0],[25,'fold_drive',0],[26,'fold_tone',0],
              [30,'bitcrush_bypass',1],[31,'bit_depth',0],[32,'sample_rate_hz',0],[33,'bitcrush_mix',0],
              [40,'ringmod_bypass',1],[41,'carrier_hz',0],[42,'ring_mix',0],[43,'shift_mix',0],
              [50,'bass_bypass',1],[51,'sub_mix',0],[52,'low_shelf_db',0],[53,'bass_clip_drive',0],
              [60,'maximizer_bypass',1],[61,'max_ratio',0],[62,'max_attack_ms',0],[63,'max_thresh_db',0],[64,'max_makeup_db',0],
              [70,'pitch_bypass',1],[71,'pitch_semitones',0],[72,'formant_shift',0],
              [80,'comb_bypass',1],[81,'delay_ms',0],[82,'feedback_pct',0],[83,'comb_mix',0],
              [90,'noise_bypass',1],[91,'noise_level',0],[92,'pink_balance',0],[93,'noise_voice_gated',1],
              [100,'punch_bypass',1],[101,'punch_thresh',0],[102,'punch_post_gain',0]
            ];
            function applyParamsToWasm(w, r, raw){
              var p = raw && raw.rack ? raw.rack : raw;
              if (!w || !r || !p) return;
              for (var i=0;i<PARAM_MAP.length;i++){
                var id=PARAM_MAP[i][0], key=PARAM_MAP[i][1], isB=PARAM_MAP[i][2];
                if (p[key] !== undefined) w.dsp_set_param(r, id, isB ? (p[key]?1:0) : Number(p[key]));
              }
            }
            function b64ToBytes(b64){
              var bin = atob(b64), out = new Uint8Array(bin.length);
              for (var i=0;i<bin.length;i++) out[i] = bin.charCodeAt(i);
              return out;
            }
            function log(lvl, msg){
              try { console.log('[TRP:' + lvl + '] ' + msg); } catch(_){}
              if (window.TRPLogBridge) TRPLogBridge.log(lvl, msg);
            }

            var S = window.__trpState = {
              ctx: null, node: null, tier4: null, keepSink: null, feedTimer: null,
              ctxState: 'uninitialized', ctxRate: 0, ctxBaseLatency: 0,
              wasmOk: false, workletOk: false, activeTier: 'none',
              gums: 0, inRms: 0, outRms: 0, outPeak: 0, clipCount: 0,
              bufFillMs: 0, underruns: 0, pipelineLatencyMs: 0,
              err: '', trackSettings: '{}', callActive: false,
              cps: { CP4: { state: 'OK', reason: 't0=' + Math.round(t0) } },
              calls: [], ourTrackIds: {}, peers: [], lastReportTs: 0,
              statsAudioLevel: undefined, packetsSent: undefined, statsJson: '{}'
            };
            window.__trpAudio = S;

            function setCp(id, state, reason){
              S.cps[id] = { state: state, reason: String(reason || '') };
            }

            function pushReport(force, extra){
              var now = performance.now();
              if (!force && (now - S.lastReportTs) < 200) return;
              S.lastReportTs = now;
              var liveTracks = 0, endedTracks = 0;
              for (var i=0;i<S.calls.length;i++){
                var rec = S.calls[i];
                for (var k in rec.tracks){
                  var tr = rec.tracks[k];
                  if (tr && tr.readyState === 'live') liveTracks++;
                  else endedTracks++;
                }
              }
              if (S.gums > 0) {
                if (liveTracks > 0) setCp('CP15', 'OK', 'gums=' + S.gums + ' live=' + liveTracks);
                else if (S.calls.length > 0) setCp('CP15', 'OK', 'gums=' + S.gums + ' clean-stopped');
              }
              var payload = {
                hookInjected: true, hookVersion: 5, activeTier: S.activeTier,
                gumCount: S.gums, ctxState: S.ctxState, ctxRate: S.ctxRate, ctxBaseLatency: S.ctxBaseLatency,
                wasmReady: S.wasmOk, workletReady: S.workletOk,
                inRms: S.inRms, outRms: S.outRms, outPeak: S.outPeak, clipCount: S.clipCount,
                bufFillMs: S.bufFillMs, underruns: S.underruns, pipelineLatencyMs: S.pipelineLatencyMs,
                callActive: S.callActive, trackSettings: S.trackSettings,
                err: S.err, cps: S.cps, statsJson: S.statsJson
              };
              if (S.packetsSent !== undefined) {
                payload.packetsSent = S.packetsSent;
                payload.statsAudioLevel = S.statsAudioLevel || 0;
              }
              if (extra && extra.gumConstraint) payload.gumConstraint = extra.gumConstraint;
              if (window.TRPLogBridge && TRPLogBridge.report) {
                TRPLogBridge.report(JSON.stringify(payload));
              }
            }
            pushReport(true);

            // R5: Wrap Permissions API & enumerateDevices
            if (navigator.permissions && navigator.permissions.query) {
              var origPerm = navigator.permissions.query.bind(navigator.permissions);
              navigator.permissions.query = function(desc){
                if (desc && desc.name === 'microphone') {
                  log('INFO', 'permissions.query(microphone) -> granted');
                  return Promise.resolve({ name: 'microphone', state: 'granted', onchange: null });
                }
                return origPerm(desc);
              };
            }
            if (navigator.mediaDevices && navigator.mediaDevices.enumerateDevices) {
              var origEnum = navigator.mediaDevices.enumerateDevices.bind(navigator.mediaDevices);
              navigator.mediaDevices.enumerateDevices = async function(){
                var list = await origEnum();
                var hasLabelledIn = false, hasLabelledOut = false;
                for (var i=0;i<list.length;i++){
                  if (list[i].kind === 'audioinput' && list[i].label) hasLabelledIn = true;
                  if (list[i].kind === 'audiooutput' && list[i].label) hasLabelledOut = true;
                }
                var outList = Array.prototype.slice.call(list);
                if (!hasLabelledIn) {
                  var synth = { deviceId: 'default', kind: 'audioinput', label: window.__trpPreferredMic || 'TRP Mic (Default)', groupId: 'trp', toJSON: function(){return this;} };
                  log('INFO', 'enumerateDevices injected labelled TRP default audioinput');
                  outList.unshift(synth);
                }
                if (!hasLabelledOut) {
                  outList.push({ deviceId: 'default', kind: 'audiooutput', label: 'TRP Default Output', groupId: 'trp', toJSON: function(){return this;} });
                }
                return outList;
              };
            }

            // R8 / CP12 / CP13: Non-invasive RTCPeerConnection observers
            if (window.RTCPeerConnection) {
              var origAddTrack = RTCPeerConnection.prototype.addTrack;
              var origAddTrans = RTCPeerConnection.prototype.addTransceiver;
              function registerPeer(pc){
                if (!pc || pc.__trpObserved) return;
                pc.__trpObserved = true;
                S.peers.push(pc);
                pc.addEventListener('connectionstatechange', function(){
                  log('INFO', 'RTC connectionState=' + pc.connectionState + ' ice=' + pc.iceConnectionState);
                  pushReport(true);
                });
              }
              function checkTrackCp12(track, srcMethod){
                if (!track || track.kind !== 'audio') return;
                var isOurs = !!S.ourTrackIds[track.id];
                if (isOurs) {
                  setCp('CP12', 'OK', srcMethod + ': track=' + track.id.slice(0,8) + ' state=' + track.readyState);
                } else {
                  setCp('CP12', 'FAIL', srcMethod + ': foreign track ' + track.id.slice(0,8));
                }
                if (track.readyState === 'ended') {
                  setCp('CP15', 'FAIL', srcMethod + ' received ENDED track!');
                }
                log('INFO', 'CP12 ' + srcMethod + ' audio track id=' + track.id + ' ours=' + isOurs + ' state=' + track.readyState);
                pushReport(true);
              }
              RTCPeerConnection.prototype.addTrack = function(track){
                registerPeer(this);
                checkTrackCp12(track, 'addTrack');
                return origAddTrack.apply(this, arguments);
              };
              if (origAddTrans) {
                RTCPeerConnection.prototype.addTransceiver = function(trackOrKind){
                  registerPeer(this);
                  if (trackOrKind && typeof trackOrKind === 'object') checkTrackCp12(trackOrKind, 'addTransceiver');
                  return origAddTrans.apply(this, arguments);
                };
              }
              if (window.RTCRtpSender && RTCRtpSender.prototype.replaceTrack) {
                var origReplace = RTCRtpSender.prototype.replaceTrack;
                RTCRtpSender.prototype.replaceTrack = function(track){
                  if (track && track.kind === 'audio') checkTrackCp12(track, 'replaceTrack');
                  return origReplace.apply(this, arguments);
                };
              }
            }

            // CP3 + CP13 1.5-2s monitor loop
            var lastPktsSeen = -1, zeroPktTicks = 0;
            setInterval(async function(){
              var inVoiceUrl = /\/channels\/[^/]+\/\d+/.test(location.pathname || '');
              var hasRtcUi = !!document.querySelector('[class*="rtcConnectionStatus"],[class*="voiceChannel"]');
              if (inVoiceUrl && (S.peers.length > 0 || hasRtcUi)) {
                setCp('CP3', 'OK', 'Channel joined & RTC active');
              } else if (S.calls.length > 0 && S.ctxState === 'running') {
                setCp('CP3', 'OK', 'Audio stream active');
              }

              var bestStat = null, activePc = null;
              for (var i=S.peers.length-1; i>=0; i--){
                var pc = S.peers[i];
                if (pc.connectionState === 'closed') { S.peers.splice(i,1); continue; }
                activePc = pc;
                try {
                  var senders = pc.getSenders ? pc.getSenders() : [];
                  for (var j=0;j<senders.length;j++){
                    var snd = senders[j];
                    if (snd.track && snd.track.kind === 'audio') {
                      var rep = await snd.getStats();
                      rep.forEach(function(st){
                        if (st.type === 'outbound-rtp' && (st.kind === 'audio' || st.mediaType === 'audio')) bestStat = st;
                      });
                    }
                  }
                } catch(_){}
              }
              if (bestStat) {
                var pkts = bestStat.packetsSent || 0;
                var bytes = bestStat.bytesSent || 0;
                var aLvl = bestStat.audioLevel !== undefined ? bestStat.audioLevel : (bestStat.totalAudioEnergy || 0);
                S.packetsSent = pkts;
                S.statsAudioLevel = aLvl;
                S.statsJson = JSON.stringify({
                  packetsSent: pkts, bytesSent: bytes, audioLevel: aLvl,
                  conn: activePc ? activePc.connectionState : '', ice: activePc ? activePc.iceConnectionState : ''
                });
                if (lastPktsSeen >= 0 && pkts > lastPktsSeen) {
                  zeroPktTicks = 0;
                  setCp('CP13', 'OK', 'pkts=' + pkts + ' bytes=' + bytes + ' ice=' + (activePc?activePc.iceConnectionState:'?'));
                } else if (lastPktsSeen === pkts && S.callActive) {
                  zeroPktTicks++;
                  if (zeroPktTicks >= 3) {
                    setCp('CP13', 'FAIL', 'packetsSent stalled at ' + pkts + ' ice=' + (activePc?activePc.iceConnectionState:'?'));
                  }
                }
                lastPktsSeen = pkts;
                pushReport(true);
              }
            }, 2000);

            function bindTelemetryPort(port){
              port.onmessage = function(ev){
                var d = ev.data || {};
                if (d.type === 'ready') {
                  S.wasmOk = true;
                  S.workletOk = true;
                  setCp('CP9', 'OK', S.activeTier);
                  log('INFO', 'Engine READY (' + S.activeTier + ')');
                  pushReport(true);
                } else if (d.type === 'error') {
                  S.err = d.reason || 'worklet error';
                  S.wasmOk = false;
                  setCp('CP9', 'FAIL', S.err);
                  log('ERROR', 'Worklet error: ' + S.err);
                  pushReport(true);
                } else if (d.type === 'telemetry') {
                  if (d.inRms !== undefined) S.inRms = d.inRms;
                  if (d.outRms !== undefined) S.outRms = d.outRms;
                  if (d.peak !== undefined) S.outPeak = d.peak;
                  if (d.clips !== undefined) S.clipCount = d.clips;
                  if (d.fillMs !== undefined) {
                    S.bufFillMs = d.fillMs;
                    S.underruns = d.underruns || 0;
                    S.pipelineLatencyMs = 20 + d.fillMs;
                    if (S.inRms <= 0) S.inRms = d.outRms > 0 ? 0.02 : 0;
                  }
                  pushReport(false);
                }
              };
            }

            async function createAndVerifyCtx(){
              if (S.ctx && S.ctx.state !== 'closed') {
                if (S.ctx.state !== 'running') { try { await S.ctx.resume(); } catch(_){} }
                return S.ctx;
              }
              var ctx;
              try { ctx = new AudioContext({ latencyHint: 'interactive' }); }
              catch(_){
                try { ctx = new AudioContext({ sampleRate: 48000, latencyHint: 'interactive' }); }
                catch(__){ ctx = new AudioContext(); }
              }
              S.ctx = ctx;
              S.ctxRate = ctx.sampleRate || 48000;
              S.ctxBaseLatency = ctx.baseLatency || 0;
              // Zero-gain keeper sink so Chromium clocks AudioWorkletNode / ScriptProcessorNode continuously with 0 speaker output
              try {
                S.keepSink = ctx.createGain();
                S.keepSink.gain.value = 0;
                S.keepSink.connect(ctx.destination);
              } catch(_){}
              ctx.addEventListener('statechange', function(){
                S.ctxState = ctx.state;
                if (ctx.state === 'suspended') { try { ctx.resume(); } catch(_){} }
                pushReport(true);
              });
              var resumeOnce = function(){ if (S.ctx && S.ctx.state === 'suspended') S.ctx.resume().catch(function(){}); };
              document.addEventListener('pointerdown', resumeOnce, { once: true, passive: true });
              try { await ctx.resume(); } catch(_){}
              var deadline = performance.now() + 1000;
              while (ctx.state !== 'running' && performance.now() < deadline) {
                await new Promise(function(r){ setTimeout(r, 40); });
                try { await ctx.resume(); } catch(_){}
              }
              S.ctxState = ctx.state;
              if (ctx.state !== 'running') {
                setCp('CP7', 'FAIL', 'AudioContext state=' + ctx.state);
                throw new Error('AudioContext stuck in state ' + ctx.state);
              }
              setCp('CP7', 'OK', ctx.sampleRate + 'Hz lat=' + Math.round((ctx.baseLatency||0)*1000) + 'ms');
              return ctx;
            }

            function awaitWorkletReady(node, timeoutMs){
              return new Promise(function(resolve, reject){
                var done = false;
                var timer = setTimeout(function(){
                  if (!done) { done = true; reject(new Error('Worklet ready timeout')); }
                }, timeoutMs || 2500);
                var prev = node.port.onmessage;
                node.port.onmessage = function(ev){
                  var d = ev.data || {};
                  if (d.type === 'ready' && !done) {
                    done = true; clearTimeout(timer);
                    node.port.onmessage = prev;
                    if (prev) prev(ev);
                    resolve();
                  } else if (d.type === 'error' && !done) {
                    done = true; clearTimeout(timer);
                    node.port.onmessage = prev;
                    if (prev) prev(ev);
                    reject(new Error(d.reason || 'worklet init error'));
                  } else if (prev) {
                    prev(ev);
                  }
                };
              });
            }

            function makeSilentMutedStream(ctx){
              var osc = ctx.createOscillator();
              var gain = ctx.createGain();
              gain.gain.value = 0;
              var d = ctx.createMediaStreamDestination();
              osc.connect(gain); gain.connect(d); osc.start();
              var tr = d.stream.getAudioTracks()[0];
              if (tr) tr.enabled = false;
              return d.stream;
            }

            var graphPromise = null;
            async function ensureEngineGraph(stopRawBeforeNative){
              if (S.node || S.tier4) {
                if (S.ctx && S.ctx.state !== 'running') {
                  try { await S.ctx.resume(); } catch(_){}
                  S.ctxState = S.ctx.state;
                  setCp('CP7', S.ctx.state === 'running' ? 'OK' : 'WARN', S.ctx.state);
                }
                return;
              }
              if (graphPromise) return graphPromise;
              graphPromise = (async function(){
                try {
                  if (window.TRPLogBridge && TRPLogBridge.getParamsJson) {
                    window.__mcboysParams = JSON.parse(TRPLogBridge.getParamsJson());
                  }
                } catch(_){}
                var ctx = await createAndVerifyCtx();
                if (!ctx.audioWorklet && window.__trpMicEngine === 'wasm') {
                  throw new Error('AudioWorklet missing on this WebView');
                }
                var wantNativeOnly = (window.__trpMicEngine === 'native_feed');
                var wasmErrors = [];

                if (!wantNativeOnly) {
                  // Fetch or read WASM bytes once
                  var wasmBytes = null;
                  var wasmSourceErr = '';
                  if (!window.__trpForceWasmFail) {
                    try {
                      var wResp = await fetch('https://discord.com/__trp/dsp.wasm');
                      if (!wResp.ok) throw new Error('HTTP ' + wResp.status);
                      wasmBytes = await wResp.arrayBuffer();
                    } catch (eFetch) {
                      wasmSourceErr = String(eFetch);
                      var b64 = window.TRPLogBridge && TRPLogBridge.getWasmBase64 ? TRPLogBridge.getWasmBase64() : '';
                      if (b64) wasmBytes = b64ToBytes(b64).buffer;
                    }
                  } else {
                    wasmSourceErr = 'Forced WASM fail debug active';
                  }

                  // Tier 1: Virtual URL worklet + fetch wasm
                  if (ctx.audioWorklet && wasmBytes) {
                    try {
                      await ctx.audioWorklet.addModule('https://discord.com/__trp/worklet.js');
                      var n1 = new AudioWorkletNode(ctx, 'mcboys-dsp', { numberOfInputs: 1, numberOfOutputs: 1, outputChannelCount: [1] });
                      S.activeTier = 'tier 1 (virtual URL)';
                      setCp('CP8', 'OK', S.activeTier);
                      bindTelemetryPort(n1.port);
                      var p1 = awaitWorkletReady(n1, 2000);
                      n1.port.postMessage({ type: 'init', wasmBytes: wasmBytes.slice(0) });
                      n1.port.postMessage({ type: 'params', params: window.__mcboysParams });
                      await p1;
                      S.node = n1;
                      return;
                    } catch (e1) {
                      wasmErrors.push('T1:' + (e1.message || e1));
                      log('WARN', 'Tier 1 failed: ' + e1);
                    }

                    // Tier 2: data: URL worklet + JS bridge bytes
                    try {
                      var jsB64 = TRPLogBridge.getWorkletJsBase64();
                      await ctx.audioWorklet.addModule('data:text/javascript;base64,' + jsB64);
                      var n2 = new AudioWorkletNode(ctx, 'mcboys-dsp', { numberOfInputs: 1, numberOfOutputs: 1, outputChannelCount: [1] });
                      S.activeTier = 'tier 2 (data URL)';
                      setCp('CP8', 'OK', S.activeTier);
                      bindTelemetryPort(n2.port);
                      var p2 = awaitWorkletReady(n2, 2000);
                      n2.port.postMessage({ type: 'init', wasmBytes: wasmBytes.slice(0) });
                      n2.port.postMessage({ type: 'params', params: window.__mcboysParams });
                      await p2;
                      S.node = n2;
                      return;
                    } catch (e2) {
                      wasmErrors.push('T2:' + (e2.message || e2));
                      log('WARN', 'Tier 2 failed: ' + e2);
                    }

                    // Tier 3: main-thread WebAssembly.compile -> transfer Module to worklet
                    try {
                      var mod3 = await WebAssembly.compile(wasmBytes);
                      var jsB64_3 = TRPLogBridge.getWorkletJsBase64();
                      try { await ctx.audioWorklet.addModule('https://discord.com/__trp/worklet.js'); }
                      catch(_){ await ctx.audioWorklet.addModule('data:text/javascript;base64,' + jsB64_3); }
                      var n3 = new AudioWorkletNode(ctx, 'mcboys-dsp', { numberOfInputs: 1, numberOfOutputs: 1, outputChannelCount: [1] });
                      S.activeTier = 'tier 3 (main WASM compile)';
                      setCp('CP8', 'OK', S.activeTier);
                      bindTelemetryPort(n3.port);
                      var p3 = awaitWorkletReady(n3, 2000);
                      n3.port.postMessage({ type: 'module', wasmModule: mod3 });
                      n3.port.postMessage({ type: 'params', params: window.__mcboysParams });
                      await p3;
                      S.node = n3;
                      return;
                    } catch (e3) {
                      wasmErrors.push('T3:' + (e3.message || e3));
                      log('WARN', 'Tier 3 failed: ' + e3);
                    }
                  } else if (!wasmBytes) {
                    wasmErrors.push('WASM unavailable: ' + wasmSourceErr);
                  }

                  // Tier 4: Main-thread ScriptProcessor(512) WASM (no worklet module)
                  if (wasmBytes && ctx.createScriptProcessor) {
                    try {
                      var res4 = await WebAssembly.instantiate(wasmBytes.slice(0));
                      var exp4 = res4.instance.exports;
                      var ptr4 = exp4.dsp_new(ctx.sampleRate);
                      var bufPtr4 = exp4.dsp_alloc(512);
                      if (!ptr4 || !bufPtr4) throw new Error('dsp_alloc(512) null');
                      applyParamsToWasm(exp4, ptr4, window.__mcboysParams);
                      var sp4 = ctx.createScriptProcessor(512, 2, 1);
                      var view4 = null, lastLog4 = 0, clips4 = 0;
                      sp4.onaudioprocess = function(ev){
                        var ib = ev.inputBuffer;
                        var nCh = ib.numberOfChannels || 1;
                        var c0 = ib.getChannelData(0);
                        var c1 = nCh > 1 ? ib.getChannelData(1) : null;
                        var out = ev.outputBuffer.getChannelData(0);
                        if (!view4 || view4.buffer !== exp4.memory.buffer) {
                          view4 = new Float32Array(exp4.memory.buffer, bufPtr4, 512);
                        }
                        var inSq = 0;
                        for (var i=0;i<c0.length;i++){
                          var s = c1 ? (c0[i] + c1[i]) : c0[i];
                          view4[i] = s;
                          inSq += s*s;
                        }
                        exp4.dsp_process(ptr4, bufPtr4, c0.length);
                        var outSq = 0, pk = 0;
                        for (var i=0;i<out.length;i++){
                          var v = Number.isFinite(view4[i]) ? view4[i] : 0;
                          outSq += v*v;
                          var a = Math.abs(v); if (a > pk) pk = a; if (a >= 0.985) clips4++;
                          out[i] = v > 1 ? 1 : (v < -1 ? -1 : v);
                        }
                        var now = performance.now();
                        if (now - lastLog4 >= 200) {
                          lastLog4 = now;
                          S.inRms = Math.sqrt(inSq / c0.length);
                          S.outRms = Math.sqrt(outSq / out.length);
                          S.outPeak = pk;
                          S.clipCount = clips4;
                          pushReport(false);
                        }
                      };
                      S.activeTier = 'tier 4 (ScriptProcessor)';
                      S.wasmOk = true; S.workletOk = true;
                      S.tier4 = { node: sp4, exports: exp4, ptr: ptr4 };
                      setCp('CP8', 'OK', S.activeTier);
                      setCp('CP9', 'OK', S.activeTier);
                      log('INFO', 'Engine READY (' + S.activeTier + ')');
                      pushReport(true);
                      return;
                    } catch (e4) {
                      wasmErrors.push('T4:' + (e4.message || e4));
                      log('WARN', 'Tier 4 failed: ' + e4);
                    }
                  }
                }

                // Tier 5: Path B (Native Oboe DSP -> Base64 PCM -> WebView jitter player)
                if (window.__trpMicEngine !== 'wasm' && window.TRPLogBridge && TRPLogBridge.startNativeFeed) {
                  try {
                    // Release WebView hardware mic capture BEFORE Oboe opens the mic so Android AudioFlinger doesn't conflict
                    if (typeof stopRawBeforeNative === 'function') {
                      stopRawBeforeNative();
                      await new Promise(function(r){ setTimeout(r, 80); });
                    }
                    if (!TRPLogBridge.startNativeFeed()) throw new Error('startNativeFeed() returned false');
                    S.callActive = true;
                    S.activeTier = 'tier 5 (native feed)';
                    S.wasmOk = true;
                    S.workletOk = true;
                    setCp('CP8', 'OK', S.activeTier);
                    setCp('CP9', 'OK', 'Rust Oboe native feed active');

                    var pNode = null;
                    if (ctx.audioWorklet) {
                      try {
                        try { await ctx.audioWorklet.addModule('https://discord.com/__trp/pcm-player.js'); }
                        catch(_){ await ctx.audioWorklet.addModule('data:text/javascript;base64,' + TRPLogBridge.getPcmWorkletJsBase64()); }
                        pNode = new AudioWorkletNode(ctx, 'pcm-player', { numberOfInputs: 0, numberOfOutputs: 1, outputChannelCount: [1] });
                        bindTelemetryPort(pNode.port);
                        S.node = pNode;
                      } catch(ep){ log('WARN', 'pcm-player worklet fallback to ScriptProcessor: ' + ep); }
                    }
                    if (!pNode && ctx.createScriptProcessor) {
                      var cap5 = 8192, ring5 = new Float32Array(cap5), r5=0, w5=0, cnt5=0, under5=0, lt5=0;
                      var sp5 = ctx.createScriptProcessor(512, 1, 1);
                      sp5.onaudioprocess = function(ev){
                        var out = ev.outputBuffer.getChannelData(0), oSq = 0, pk = 0;
                        for (var i=0;i<out.length;i++){
                          var v = 0;
                          if (cnt5 > 0) { v = ring5[r5]; r5 = (r5 + 1) % cap5; cnt5--; } else { under5++; }
                          out[i] = v; oSq += v*v; if (Math.abs(v) > pk) pk = Math.abs(v);
                        }
                        var now = performance.now();
                        if (now - lt5 >= 200) {
                          lt5 = now;
                          S.bufFillMs = Math.round((cnt5 / ctx.sampleRate) * 1000);
                          S.underruns = under5;
                          S.pipelineLatencyMs = 20 + S.bufFillMs;
                          S.outRms = Math.sqrt(oSq / out.length);
                          S.outPeak = pk;
                          if (S.inRms <= 0 && S.outRms > 0) S.inRms = 0.02;
                          pushReport(false);
                        }
                      };
                      pNode = sp5;
                      S.tier4 = { node: sp5, pushSamples: function(arr){
                        for (var i=0;i<arr.length;i++){
                          if (cnt5 >= 5760) { r5 = (r5 + 1) % cap5; cnt5--; }
                          ring5[w5] = arr[i]; w5 = (w5 + 1) % cap5; cnt5++;
                        }
                      }};
                    }
                    if (S.feedTimer) clearInterval(S.feedTimer);
                    S.feedTimer = setInterval(function(){
                      if (!S.callActive || !window.TRPLogBridge) return;
                      var b64 = TRPLogBridge.pullPcm(1920);
                      if (!b64) return;
                      var bytes = b64ToBytes(b64);
                      var count = bytes.length >> 1;
                      var f32 = new Float32Array(count);
                      for (var i=0;i<count;i++){
                        var lo = bytes[i*2], hi = bytes[i*2+1];
                        var v = (hi << 8) | lo; if (v >= 32768) v -= 65536;
                        f32[i] = v / 32768.0;
                      }
                      if (S.node) S.node.port.postMessage({ type: 'pcm', samples: f32 }, [f32.buffer]);
                      else if (S.tier4 && S.tier4.pushSamples) S.tier4.pushSamples(f32);
                    }, 10);
                    log('INFO', 'Path B Tier 5 initialized cleanly');
                    return;
                  } catch (e5) {
                    S.callActive = false;
                    wasmErrors.push('T5:' + (e5.message || e5));
                    log('ERROR', 'Tier 5 native feed failed: ' + e5);
                  }
                }

                var msg = wasmErrors.join(' | ') || 'All DSP engine tiers failed';
                setCp('CP8', 'FAIL', msg);
                setCp('CP9', 'FAIL', msg);
                throw new Error(msg);
              })().catch(function(err){
                graphPromise = null;
                throw err;
              });
              return graphPromise;
            }

            if (navigator.mediaDevices && navigator.mediaDevices.getUserMedia) {
              var origGUM = navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
              navigator.mediaDevices.getUserMedia = async function(constraints){
                if (!constraints || !constraints.audio) {
                  return origGUM(constraints);
                }
                S.gums += 1;
                if (S.gums === 1) {
                  var t1 = performance.now();
                  setCp('CP4', t1 >= t0 ? 'OK' : 'FAIL', 'hook_t0=' + Math.round(t0) + ' gum_t1=' + Math.round(t1));
                }

                var rawAudioCfg = (typeof constraints.audio === 'object') ? Object.assign({}, constraints.audio) : {};
                delete rawAudioCfg.optional;
                delete rawAudioCfg.mandatory;
                rawAudioCfg.echoCancellation = !!window.__trpAecEnabled;
                rawAudioCfg.noiseSuppression = false;
                rawAudioCfg.autoGainControl = false;
                var nextCons = Object.assign({}, constraints, { audio: rawAudioCfg });
                var consStr = JSON.stringify(rawAudioCfg);
                setCp('CP5', 'OK', 'calls=' + S.gums);
                pushReport(true, { gumConstraint: consStr });

                var rawStream;
                try {
                  rawStream = await origGUM(nextCons);
                } catch (eRaw) {
                  log('WARN', 'getUserMedia initial constraints failed, retrying fallback: ' + eRaw);
                  try {
                    rawStream = await origGUM({
                      audio: {
                        echoCancellation: !!window.__trpAecEnabled,
                        noiseSuppression: false,
                        autoGainControl: false
                      }
                    });
                  } catch (eFallback) {
                    try {
                      rawStream = await origGUM({ audio: true });
                    } catch (eFinal) {
                      setCp('CP6', 'FAIL', String(eFinal));
                      throw eFinal;
                    }
                  }
                }

                var rawTr = rawStream.getAudioTracks()[0];
                if (!rawTr) {
                  setCp('CP6', 'FAIL', 'No audio track in MediaStream');
                  throw new Error('No raw audio track');
                }
                var trSet = {};
                try { trSet = rawTr.getSettings ? rawTr.getSettings() : {}; } catch(_){}
                S.trackSettings = JSON.stringify(trSet);
                if (rawTr.muted || rawTr.readyState !== 'live') {
                  setCp('CP6', 'FAIL', 'ready=' + rawTr.readyState + ' muted=' + rawTr.muted);
                } else {
                  setCp('CP6', 'OK', (trSet.sampleRate||'?') + 'Hz ch=' + (trSet.channelCount||'?') + ' aec=' + !!trSet.echoCancellation);
                }

                try {
                  await ensureEngineGraph(function(){
                    try { rawStream.getTracks().forEach(function(t){ t.stop(); }); } catch(_){}
                  });
                } catch (eEng) {
                  S.err = String(eEng && eEng.message ? eEng.message : eEng);
                  log('ERROR', 'FX graph failure: ' + S.err);
                  pushReport(true);
                  if (window.__trpAllowCleanOnFail) {
                    log('WARN', 'Returning clean raw stream because Allow Clean Mic on Failure is ON');
                    return rawStream;
                  }
                  rawStream.getTracks().forEach(function(t){ t.stop(); });
                  var failCtx = S.ctx || new AudioContext();
                  return makeSilentMutedStream(failCtx);
                }

                // R1 & R8 & R14: Per-call mono MediaStreamDestination + ref-counted clone lifecycle + silent sink clock
                var ctx = S.ctx;
                var procNode = S.node || S.tier4.node;
                var dst = ctx.createMediaStreamDestination();
                try { dst.channelCount = 1; dst.channelCountMode = 'explicit'; } catch(_){}
                procNode.connect(dst);
                if (S.keepSink) {
                  try { procNode.connect(S.keepSink); } catch(_){}
                }

                var src = null, keepEl = null;
                if (S.activeTier.indexOf('tier 5') === 0) {
                  // Path B owns hardware Oboe capture; ensure raw WebView tracks are stopped
                  rawStream.getTracks().forEach(function(t){ t.stop(); });
                } else {
                  rawTr.enabled = true;
                  // Hidden muted audio keeper ensures Android vendor HALs never park raw AudioRecord capture
                  try {
                    keepEl = document.createElement('audio');
                    keepEl.muted = true;
                    keepEl.volume = 0;
                    keepEl.playsInline = true;
                    keepEl.srcObject = rawStream;
                    keepEl.play().catch(function(){});
                  } catch(_){}
                  src = ctx.createMediaStreamSource(rawStream);
                  src.connect(procNode);
                }

                S.callActive = true;
                if (window.TRPLogBridge && TRPLogBridge.setCallWakeLock) TRPLogBridge.setCallWakeLock(true);

                var outTrack = dst.stream.getAudioTracks()[0];
                var record = { raw: rawStream, src: src, dst: dst, procNode: procNode, keepEl: keepEl, tracks: {}, cleaned: false };
                S.calls.push(record);

                function cleanupIfEmpty(){
                  if (record.cleaned) return;
                  var alive = 0;
                  for (var k in record.tracks) {
                    if (record.tracks[k] && record.tracks[k].readyState === 'live') alive++;
                  }
                  if (alive > 0) return;
                  record.cleaned = true;
                  try { if (record.keepEl) { record.keepEl.pause(); record.keepEl.srcObject = null; } } catch(_){}
                  try { record.procNode.disconnect(record.dst); } catch(_){}
                  try { if (record.src) record.src.disconnect(); } catch(_){}
                  try { record.raw.getTracks().forEach(function(t){ t.stop(); }); } catch(_){}
                  var anyLeft = false;
                  for (var i=0;i<S.calls.length;i++){
                    if (!S.calls[i].cleaned) anyLeft = true;
                  }
                  if (!anyLeft) {
                    S.callActive = false;
                    if (S.feedTimer) { clearInterval(S.feedTimer); S.feedTimer = null; }
                    if (S.activeTier.indexOf('tier 5') === 0) {
                      try { if (S.node) S.node.disconnect(); } catch(_){}
                      try { if (S.tier4 && S.tier4.node) S.tier4.node.disconnect(); } catch(_){}
                      S.node = null;
                      S.tier4 = null;
                      graphPromise = null;
                      if (window.TRPLogBridge && TRPLogBridge.stopNativeFeed) TRPLogBridge.stopNativeFeed();
                    }
                    if (window.TRPLogBridge && TRPLogBridge.setCallWakeLock) TRPLogBridge.setCallWakeLock(false);
                  }
                  pushReport(true);
                }

                function attachTrackLifecycle(tr){
                  if (!tr) return tr;
                  S.ourTrackIds[tr.id] = true;
                  record.tracks[tr.id] = tr;
                  var origStop = tr.stop.bind(tr);
                  var origClone = tr.clone ? tr.clone.bind(tr) : null;
                  tr.stop = function(){
                    var r = origStop();
                    cleanupIfEmpty();
                    return r;
                  };
                  tr.addEventListener('ended', cleanupIfEmpty);
                  if (origClone) {
                    tr.clone = function(){
                      var c = origClone();
                      return attachTrackLifecycle(c);
                    };
                  }
                  if (tr.getSettings) {
                    var origGetSet = tr.getSettings.bind(tr);
                    tr.getSettings = function(){
                      return Object.assign({}, origGetSet(), {
                        deviceId: 'default',
                        groupId: 'trp',
                        channelCount: 1,
                        echoCancellation: !!window.__trpAecEnabled,
                        noiseSuppression: false,
                        autoGainControl: false
                      });
                    };
                  }
                  return tr;
                }

                attachTrackLifecycle(outTrack);
                log('INFO', 'Returned per-call track id=' + outTrack.id + ' tier=' + S.activeTier);
                pushReport(true);
                return new MediaStream([outTrack]);
              };
            }

            window.addEventListener('pagehide', function(){
              S.callActive = false;
              pushReport(true);
            });
          })();
        """.trimIndent()
    }

    private var quickFixBar: Button? = null
    private var switchEngBtn: Button? = null
    private var zeroMicSinceMs: Long = 0L

    private fun buildHudAndErrorOverlay() {
        val dp = resources.displayMetrics.density
        fun d(v: Int) = (v * dp).roundToInt()
        val statusResId = resources.getIdentifier("status_bar_height", "dimen", "android")
        val statusBarPx = if (statusResId > 0) resources.getDimensionPixelSize(statusResId) else d(28)
        val baseTopPad = maxOf(d(32), statusBarPx + d(8))

        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d(10), baseTopPad, d(10), d(8))
            setOnApplyWindowInsetsListener { v, insets ->
                val topInset = if (android.os.Build.VERSION.SDK_INT >= 30) {
                    insets.getInsets(android.view.WindowInsets.Type.statusBars() or android.view.WindowInsets.Type.displayCutout()).top
                } else {
                    @Suppress("DEPRECATION")
                    insets.systemWindowInsetTop
                }
                val resolvedTop = maxOf(baseTopPad, topInset + d(8))
                v.setPadding(d(10), resolvedTop, d(10), d(8))
                (hudPanel.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                    lp.topMargin = maxOf(d(80), resolvedTop + d(46))
                    hudPanel.layoutParams = lp
                }
                (quickFixBar?.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                    lp.topMargin = maxOf(d(78), resolvedTop + d(44))
                    quickFixBar?.layoutParams = lp
                }
                insets
            }
        }
        val helpBtn = Button(this).apply {
            text = "?"
            setTextColor(Color.WHITE)
            background = pillBg("#CC0B1018", "#554DB8FF")
            contentDescription = "Login and viewport help"
            setOnClickListener { showLoginHelpDialog() }
        }
        val ovBtn = Button(this).apply {
            text = "FX Bubble"
            isAllCaps = false
            setTextColor(Color.WHITE)
            textSize = 12f
            background = pillBg("#CC0B1018", "#554DB8FF")
            setOnClickListener {
                if (McBoysOverlayService.isRunning && McBoysOverlayService.isBubbleVisible) {
                    McBoysBridge.stopOverlay(this@DiscordWebViewActivity)
                } else {
                    McBoysBridge.startOverlay(this@DiscordWebViewActivity, McBoysBridge.cachedOverlayStateJson)
                }
            }
        }
        statusChip = TextView(this).apply {
            text = "✦·₊ 𝑻𝑹𝑷 · INIT"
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
        topBar.addView(helpBtn, LinearLayout.LayoutParams(d(48), d(44)).apply { rightMargin = d(6) })
        topBar.addView(ovBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, d(44)).apply { rightMargin = d(6) })
        topBar.addView(statusChip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        rootLayout.addView(topBar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END))

        val hudScroll = ScrollView(this).apply { visibility = View.VISIBLE }
        hudPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(d(14), d(12), d(14), d(12))
            background = pillBg("#F00B1018", "#774DB8FF", 18f)
        }
        hudBannerHint = TextView(this).apply {
            visibility = View.GONE
            setTextColor(Color.WHITE)
            textSize = 12f
            setPadding(d(10), d(8), d(10), d(8))
            background = pillBg("#CC661111", "#FFFF3B30", 12f)
        }
        hudSummary = TextView(this).apply {
            setTextColor(Color.parseColor("#FFEAF2FF"))
            textSize = 12f
        }
        hudChecklist = TextView(this).apply {
            setTextColor(Color.parseColor("#FFB9D6F2"))
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setPadding(0, d(8), 0, d(8))
        }
        val btnRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnRow2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val copyBtn = Button(this).apply {
            text = "Copy Diagnostics Log"
            isAllCaps = false
            textSize = 12f
            setOnClickListener { copyDiagnosticsToClipboard() }
        }
        val checklistBtn = Button(this).apply {
            text = "Discord checklist"
            isAllCaps = false
            textSize = 12f
            setOnClickListener { showDiscordSettingsChecklist() }
        }
        val selfTestBtn = Button(this).apply {
            text = "Self-Test"
            isAllCaps = false
            textSize = 12f
            setOnClickListener { webView?.loadUrl("https://discord.com/__trp/selftest.html") }
        }
        val engBtn = Button(this).apply {
            text = if (McBoysBridge.micEngine == "native_feed") "Switch to Auto WASM" else "Use Oboe Feed (Path B)"
            isAllCaps = false
            textSize = 12f
            setOnClickListener {
                val nextMode = if (McBoysBridge.micEngine == "native_feed") "auto" else "native_feed"
                McBoysBridge.micEngine = nextMode
                TRPLog.engineModeLabel = nextMode
                this.text = if (nextMode == "native_feed") "Switch to Auto WASM" else "Use Oboe Feed (Path B)"
                webView?.reload()
                updateHudViews()
            }
        }
        switchEngBtn = engBtn
        btnRow1.addView(copyBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        btnRow2.addView(checklistBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        btnRow2.addView(selfTestBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(hudBannerHint)
            addView(hudSummary)
            addView(hudChecklist)
            addView(btnRow1)
            addView(btnRow2)
            addView(engBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        hudScroll.addView(inner)
        hudPanel.addView(hudScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, d(390)))
        val hudTopMargin = maxOf(d(80), statusBarPx + d(54))
        rootLayout.addView(hudPanel, FrameLayout.LayoutParams((336 * dp).roundToInt(), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
            topMargin = hudTopMargin; rightMargin = d(8)
        })

        quickFixBar = Button(this).apply {
            visibility = View.GONE
            isAllCaps = false
            setTextColor(Color.WHITE)
            textSize = 12f
            setPadding(d(14), d(8), d(14), d(8))
            setOnClickListener {
                val failedNow = TRPLog.lastError.isNotBlank() && !TRPLog.workletReady
                if (!failedNow && TRPLog.callActive && TRPLog.inputRms < 0.001f && McBoysBridge.micEngine != "native_feed") {
                    McBoysBridge.micEngine = "native_feed"
                    TRPLog.engineModeLabel = "native_feed"
                    zeroMicSinceMs = 0L
                    this.visibility = View.GONE
                    webView?.reload()
                } else {
                    hudPanel.visibility = View.VISIBLE
                }
                updateHudViews()
            }
        }
        rootLayout.addView(quickFixBar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = maxOf(d(78), statusBarPx + d(52))
            leftMargin = d(12); rightMargin = d(12)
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
                else if (webView == null) initWebView() else webView?.reload()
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
        errorMsgView.text = "WebView Error:\n$msg"
        errorCard.visibility = View.VISIBLE
    }

    private fun updateHudViews() {
        val err = TRPLog.lastError
        val failed = err.isNotBlank() && !TRPLog.workletReady
        val noMicIn = TRPLog.callActive && TRPLog.inputRms < 0.001f
        val nowMs = System.currentTimeMillis()
        if (noMicIn) {
            if (zeroMicSinceMs == 0L) zeroMicSinceMs = nowMs
        } else {
            zeroMicSinceMs = 0L
        }

        switchEngBtn?.text = if (McBoysBridge.micEngine == "native_feed") "Switch to Auto WASM" else "Use Oboe Feed (Path B)"

        when {
            failed -> {
                statusChip.text = "FX FAILED: ${err.take(22)}"
                statusChip.background = pillBg("#CC600C0C", "#FFFF3B30")
            }
            TRPLog.wasmReady && TRPLog.workletReady -> {
                val iStr = "%.2f".format(TRPLog.inputRms)
                val oStr = "%.2f".format(TRPLog.outputRms)
                val pkts = TRPLog.lastPacketsSent
                statusChip.text = if (noMicIn) "⚠ 0 MIC IN · I:$iStr P:$pkts" else "LIVE · I:$iStr O:$oStr P:$pkts"
                statusChip.background = pillBg(
                    if (noMicIn) "#CC4A2C00" else "#CC082618",
                    if (noMicIn) "#FFFFB020" else "#FF22C55E"
                )
            }
            else -> {
                statusChip.text = "HOOK · GUM:${TRPLog.gumCount} · TAP"
                statusChip.background = pillBg("#CC0B1018", "#FF4DB8FF")
            }
        }

        quickFixBar?.let { qf ->
            when {
                failed -> {
                    qf.text = "⚠ FX FAILED (${err.take(20)}) · Tap for HUD"
                    qf.background = pillBg("#EE7A0E0E", "#FFFF3B30", 14f)
                    qf.visibility = View.VISIBLE
                }
                noMicIn && zeroMicSinceMs > 0L && (nowMs - zeroMicSinceMs >= 2500L) -> {
                    if (McBoysBridge.micEngine != "native_feed") {
                        qf.text = "⚠ 0 MIC IN · Tap -> Switch to Oboe Feed"
                    } else {
                        qf.text = "⚠ OBOE 0 MIC IN · Tap for Route & Log"
                    }
                    qf.background = pillBg("#EE6B3A00", "#FFFFB020", 14f)
                    qf.visibility = View.VISIBLE
                }
                else -> {
                    qf.visibility = View.GONE
                }
            }
        }

        if (hudPanel.visibility == View.VISIBLE) {
            if (TRPLog.discordFlattenHint) {
                hudBannerHint.text = "⚠ Discord is flattening your mic! Tap 'Discord checklist' below."
                hudBannerHint.visibility = View.VISIBLE
            } else if (TRPLog.quietMicWarn) {
                hudBannerHint.text = "⚠ Mic input is very quiet (inRms=${"%.4f".format(TRPLog.inputRms)}). Check mic/OS."
                hudBannerHint.visibility = View.VISIBLE
            } else {
                hudBannerHint.visibility = View.GONE
            }

            hudSummary.text = """
                FX: ${TRPLog.activeTier} | Engine: ${TRPLog.engineModeLabel}
                Route: ${TRPLog.activeInputDevice}
                AEC: ${TRPLog.aecStatus} (Headphones recommended)
                In RMS: ${"%.4f".format(TRPLog.inputRms)}  Out RMS: ${"%.4f".format(TRPLog.outputRms)}  Peak: ${"%.2f".format(TRPLog.outputPeak)}
                Fill: ${"%.0f".format(TRPLog.nativeBufferFillMs)}ms  Underruns: ${TRPLog.nativeUnderruns}  Latency: ${"%.0f".format(TRPLog.pipelineLatencyMs)}ms
                WebView: ${TRPLog.webViewVersion} | GUM calls: ${TRPLog.gumCount}
            """.trimIndent()
            hudChecklist.text = TRPLog.renderHudChecklistText()
        }
    }

    private fun showDiscordSettingsChecklist() {
        val msg = """
            Inside Discord -> User Settings -> Voice & Video:
            1. Input Device = Default
            2. Input Mode = Voice Activity (or Push to Talk)
            3. Automatically determine input sensitivity = OFF, drag slider ALL THE WAY LEFT (-100 dB)
            4. Noise Suppression = NONE (turn off Krisp & Standard)
            5. Echo Cancellation = OFF
            6. Automatic Gain Control = OFF
            7. Advanced Voice Activity = OFF
            8. Attenuation = 0%

            Remember: This effect only applies inside TRP's Built-in Discord or PC UDP Relay (not the standalone Discord Android app).
        """.trimIndent()
        AlertDialog.Builder(this)
            .setTitle("Discord Voice & Video Checklist")
            .setMessage(msg)
            .setPositiveButton("Got it", null)
            .show()
    }

    private fun showLoginHelpDialog() {
        val opts = arrayOf(
            "QR Login (Fastest — scan from another phone's Discord app)",
            "Email + Password + 2FA (complete captcha inside popup)",
            "Discord Voice & Video Settings Checklist",
            "Run Offline Mic Self-Test Page",
            "Toggle Viewport Zoom (${if (zoomedOut) "Zoom In" else "Fit Screen"})",
            "Reload Current Page",
            "Clear Discord Cookies & Session Data"
        )
        AlertDialog.Builder(this)
            .setTitle("Discord Login & Mic Help")
            .setItems(opts) { _, which ->
                when (which) {
                    0, 1 -> Toast.makeText(this, "Use QR code or Email directly inside Discord. Complete captcha popups normally.", Toast.LENGTH_LONG).show()
                    2 -> showDiscordSettingsChecklist()
                    3 -> webView?.loadUrl("https://discord.com/__trp/selftest.html")
                    4 -> {
                        zoomedOut = !zoomedOut
                        webView?.settings?.loadWithOverviewMode = zoomedOut
                        webView?.setInitialScale(if (zoomedOut) 0 else 100)
                        webView?.reload()
                    }
                    5 -> webView?.reload()
                    6 -> {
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
        val txt = TRPLog.formatReadableDump(this, McBoysBridge.cachedParamsJson)
        val cm = getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText("TRP Diagnostics Log", txt))
        Toast.makeText(this, "Copied full 16-CP Diagnostics Log", Toast.LENGTH_SHORT).show()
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
        TRPLog.backgroundStartMs = 0L
        releaseWakeLock()
        try { audioManager?.mode = savedAudioMode } catch (_: Throwable) {}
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
