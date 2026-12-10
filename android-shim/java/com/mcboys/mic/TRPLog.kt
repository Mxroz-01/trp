package com.mcboys.mic

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.webkit.JavascriptInterface
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewCompat
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object TRPLog {
    private const val TAG = "TRP_MIC"
    private const val MAX_LOGS = 90
    private val logs = ArrayDeque<String>(MAX_LOGS)
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Volatile var userAgent: String = ""
    @Volatile var webViewVersion: String = "unknown"
    @Volatile var hookInjected: Boolean = false
    @Volatile var gumCount: Int = 0
    @Volatile var audioCtxState: String = "uninitialized"
    @Volatile var wasmReady: Boolean = false
    @Volatile var workletReady: Boolean = false
    @Volatile var inputRms: Float = 0f
    @Volatile var outputRms: Float = 0f
    @Volatile var lastError: String = ""
    @Volatile var workletCode: String = ""
    @Volatile var onHudUpdate: (() -> Unit)? = null

    @Synchronized
    fun record(level: String, msg: String) {
        val ts = fmt.format(Date())
        val line = "[$ts][$level] $msg"
        if (logs.size >= MAX_LOGS) logs.removeFirst()
        logs.addLast(line)
        if (level == "ERROR") {
            lastError = msg
            Log.e(TAG, msg)
        } else if (level == "WARN") {
            Log.w(TAG, msg)
        } else {
            Log.d(TAG, msg)
        }
        onHudUpdate?.invoke()
    }

    @Synchronized
    fun snapshotJson(ctx: Context): String {
        val hasMic = ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val hasNotif = if (Build.VERSION.SDK_INT >= 33) {
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true
        val hasOverlay = Settings.canDrawOverlays(ctx)
        val wvVer = try {
            WebViewCompat.getCurrentWebViewPackage(ctx)?.versionName ?: webViewVersion
        } catch (_: Throwable) {
            webViewVersion
        }
        webViewVersion = wvVer

        val arr = JSONArray()
        for (l in logs) arr.put(l)

        return JSONObject().apply {
            put("record_audio_granted", hasMic)
            put("post_notifications_granted", hasNotif)
            put("overlay_granted", hasOverlay)
            put("fgs_running", McBoysOverlayService.isRunning)
            put("webview_version", wvVer)
            put("user_agent", userAgent)
            put("hook_injected", hookInjected)
            put("gum_count", gumCount)
            put("audio_ctx_state", audioCtxState)
            put("wasm_ready", wasmReady)
            put("worklet_ready", workletReady)
            put("input_rms", inputRms.toDouble())
            put("output_rms", outputRms.toDouble())
            put("last_error", lastError)
            put("logs", arr)
        }.toString()
    }

    fun jsBridge(ctx: Context): Any = object {
        @JavascriptInterface
        fun log(level: String, msg: String) {
            record(level.uppercase(Locale.US), msg)
        }

        @JavascriptInterface
        fun reportState(
            hookOk: Boolean,
            gums: Int,
            ctxState: String,
            wasmOk: Boolean,
            workletOk: Boolean,
            inRms: Float,
            outRms: Float,
            err: String
        ) {
            hookInjected = hookOk
            gumCount = gums
            audioCtxState = ctxState
            wasmReady = wasmOk
            workletReady = workletOk
            inputRms = inRms
            outputRms = outRms
            if (err.isNotEmpty()) lastError = err
            try {
                McBoysBridge.nativeDiscordAudioEvent(inRms, outRms, wasmOk && workletOk, err)
            } catch (_: Throwable) {}
            onHudUpdate?.invoke()
        }

        @JavascriptInterface
        fun getWorkletJsBase64(): String {
            val js = try {
                ctx.assets.open("worklet/mcboys-worklet.js").bufferedReader().use { it.readText() }
            } catch (_: Throwable) {
                workletCode
            }
            return android.util.Base64.encodeToString(js.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
        }
    }
}
