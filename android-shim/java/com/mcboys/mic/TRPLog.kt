package com.mcboys.mic

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewCompat
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class CheckpointStatus(
    val id: String,
    val title: String,
    var state: String = "IDLE", // "IDLE" | "OK" | "FAIL"
    var reason: String = "",
    var ts: String = ""
)

object TRPLog {
    private const val TAG = "TRP_MIC"
    private const val MAX_LOGS = 300
    private const val MAX_GUM_HISTORY = 20

    private val logs = ArrayDeque<String>(MAX_LOGS)
    private val gumConstraints = ArrayDeque<String>(MAX_GUM_HISTORY)
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val uiHandler = Handler(Looper.getMainLooper())
    private var hudFlushScheduled = false

    private val checkpoints = listOf(
        CheckpointStatus("CP1", "Android RECORD_AUDIO granted"),
        CheckpointStatus("CP2", "WebView created & Discord loaded"),
        CheckpointStatus("CP3", "Logged in & voice channel joined"),
        CheckpointStatus("CP4", "Hook installed before Discord scripts"),
        CheckpointStatus("CP5", "Discord called getUserMedia(audio)"),
        CheckpointStatus("CP6", "Raw mic stream obtained"),
        CheckpointStatus("CP7", "AudioContext running"),
        CheckpointStatus("CP8", "Worklet / player module loaded"),
        CheckpointStatus("CP9", "WASM / DSP engine ready"),
        CheckpointStatus("CP10", "Live audio entering DSP"),
        CheckpointStatus("CP11", "DSP modifying output signal"),
        CheckpointStatus("CP12", "WebRTC sender uses TRP track"),
        CheckpointStatus("CP13", "Outbound RTP packets rising"),
        CheckpointStatus("CP14", "Discord pipeline not flattening"),
        CheckpointStatus("CP15", "Survives mute/rejoin/device change"),
        CheckpointStatus("CP16", "Survives background / screen-off")
    )

    @Volatile var userAgent: String = ""
    @Volatile var webViewVersion: String = "unknown"
    @Volatile var hookInjected: Boolean = false
    @Volatile var hookVersion: Int = 0
    @Volatile var activeTier: String = "none"
    @Volatile var aecStatus: String = "auto"
    @Volatile var activeInputDevice: String = "default"
    @Volatile var engineModeLabel: String = "auto"
    @Volatile var gumCount: Int = 0
    @Volatile var audioCtxState: String = "uninitialized"
    @Volatile var audioCtxRate: Int = 0
    @Volatile var audioCtxLatencyMs: Double = 0.0
    @Volatile var wasmReady: Boolean = false
    @Volatile var workletReady: Boolean = false
    @Volatile var inputRms: Float = 0f
    @Volatile var outputRms: Float = 0f
    @Volatile var outputPeak: Float = 0f
    @Volatile var clipCount: Int = 0
    @Volatile var nativeBufferFillMs: Float = 0f
    @Volatile var nativeUnderruns: Int = 0
    @Volatile var pipelineLatencyMs: Float = 0f
    @Volatile var lastStatsJson: String = "{}"
    @Volatile var lastTrackSettings: String = "{}"
    @Volatile var discordFlattenHint: Boolean = false
    @Volatile var quietMicWarn: Boolean = false
    @Volatile var callActive: Boolean = false
    @Volatile var activePresetLabel: String = "Destroyed (78%)"
    @Volatile var lastError: String = ""
    @Volatile var workletCode: String = ""
    @Volatile var pcmWorkletCode: String = ""
    @Volatile var callBecameActiveMs: Long = 0L
    @Volatile var backgroundStartMs: Long = 0L
    @Volatile var lastPacketsSent: Long = 0L
    @Volatile var bgInitialPacketsSent: Long = 0L
    @Volatile var onHudUpdate: (() -> Unit)? = null

    private fun nowStr(): String = fmt.format(Date())

    @Synchronized
    fun record(level: String, msg: String) {
        val ts = nowStr()
        val line = "[$ts][$level] $msg"
        if (logs.size >= MAX_LOGS) logs.removeFirst()
        logs.addLast(line)
        when (level.uppercase(Locale.US)) {
            "ERROR" -> {
                lastError = msg
                Log.e(TAG, msg)
            }
            "WARN" -> Log.w(TAG, msg)
            else -> Log.d(TAG, msg)
        }
        scheduleHudFlush()
    }

    @Synchronized
    fun setCp(id: String, state: String, reason: String = "") {
        val row = checkpoints.firstOrNull { it.id == id } ?: return
        val ts = nowStr()
        if (row.state != state || row.reason != reason) {
            row.state = state
            row.reason = reason
            row.ts = ts
            if (state == "FAIL" && reason.isNotEmpty()) {
                lastError = "$id: $reason"
            }
        } else if (row.ts.isEmpty()) {
            row.ts = ts
        }
        scheduleHudFlush()
    }

    @Synchronized
    fun resetCallCheckpoints() {
        for (i in 2 until checkpoints.size) {
            checkpoints[i].state = "IDLE"
            checkpoints[i].reason = ""
            checkpoints[i].ts = ""
        }
        discordFlattenHint = false
        quietMicWarn = false
        callActive = false
        callBecameActiveMs = 0L
        inputRms = 0f
        outputRms = 0f
        outputPeak = 0f
        scheduleHudFlush()
    }

    private fun scheduleHudFlush() {
        if (hudFlushScheduled) return
        hudFlushScheduled = true
        uiHandler.postDelayed({
            hudFlushScheduled = false
            onHudUpdate?.invoke()
        }, 200L)
    }

    @Synchronized
    fun applyHookReportJson(rawJson: String) {
        try {
            val o = JSONObject(rawJson)
            if (o.has("hookInjected")) hookInjected = o.optBoolean("hookInjected", hookInjected)
            if (o.has("hookVersion")) hookVersion = o.optInt("hookVersion", hookVersion)
            if (o.has("activeTier")) activeTier = o.optString("activeTier", activeTier)
            if (o.has("gumCount")) gumCount = o.optInt("gumCount", gumCount)
            if (o.has("ctxState")) audioCtxState = o.optString("ctxState", audioCtxState)
            if (o.has("ctxRate")) audioCtxRate = o.optInt("ctxRate", audioCtxRate)
            if (o.has("ctxBaseLatency")) audioCtxLatencyMs = o.optDouble("ctxBaseLatency", audioCtxLatencyMs)
            if (o.has("wasmReady")) wasmReady = o.optBoolean("wasmReady", wasmReady)
            if (o.has("workletReady")) workletReady = o.optBoolean("workletReady", workletReady)
            if (o.has("inRms")) inputRms = o.optDouble("inRms", inputRms.toDouble()).toFloat()
            if (o.has("outRms")) outputRms = o.optDouble("outRms", outputRms.toDouble()).toFloat()
            if (o.has("outPeak")) outputPeak = o.optDouble("outPeak", outputPeak.toDouble()).toFloat()
            if (o.has("clipCount")) clipCount = o.optInt("clipCount", clipCount)
            if (o.has("bufFillMs")) nativeBufferFillMs = o.optDouble("bufFillMs", nativeBufferFillMs.toDouble()).toFloat()
            if (o.has("underruns")) nativeUnderruns = o.optInt("underruns", nativeUnderruns)
            if (o.has("pipelineLatencyMs")) pipelineLatencyMs = o.optDouble("pipelineLatencyMs", pipelineLatencyMs.toDouble()).toFloat()
            if (o.has("callActive")) {
                val active = o.optBoolean("callActive", callActive)
                if (active && !callActive) callBecameActiveMs = System.currentTimeMillis()
                if (!active) callBecameActiveMs = 0L
                callActive = active
            }
            if (o.has("trackSettings")) lastTrackSettings = o.optString("trackSettings", lastTrackSettings)
            if (o.has("gumConstraint")) {
                val c = o.optString("gumConstraint")
                if (c.isNotBlank()) {
                    if (gumConstraints.size >= MAX_GUM_HISTORY) gumConstraints.removeFirst()
                    gumConstraints.addLast("[${nowStr()}] $c")
                }
            }
            if (o.has("statsJson")) {
                lastStatsJson = o.optString("statsJson", lastStatsJson)
            }
            if (o.has("err")) {
                val err = o.optString("err")
                if (err.isNotBlank()) lastError = err
            }
            o.optJSONObject("cps")?.let { cps ->
                val keys = cps.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = cps.optJSONObject(k) ?: continue
                    setCp(k, v.optString("state", "IDLE"), v.optString("reason", ""))
                }
            }

            // Evaluate CP10 quiet mic warning & CP11 gain & CP14 flattening check
            if (callActive && inputRms > 0.001f) {
                quietMicWarn = false
                setCp("CP10", "OK", "inRms=${"%.4f".format(inputRms)}")
                val gainRatio = outputRms / inputRms.coerceAtLeast(1e-5f)
                setCp("CP11", "OK", "${"%.1f".format(gainRatio)}x peak=${"%.2f".format(outputPeak)}")
            } else if (callActive && callBecameActiveMs > 0L && (System.currentTimeMillis() - callBecameActiveMs) > 5000L && inputRms < 0.003f) {
                quietMicWarn = true
                setCp("CP10", "FAIL", "Quiet/silent OS mic (inRms=${"%.4f".format(inputRms)})")
            }

            if (o.has("statsAudioLevel") && o.has("packetsSent")) {
                val lvl = o.optDouble("statsAudioLevel", 0.0)
                val pkts = o.optLong("packetsSent", 0L)
                lastPacketsSent = pkts
                if (pkts > 20 && outputRms > 0.08f && lvl < 0.005) {
                    discordFlattenHint = true
                    setCp("CP14", "FAIL", "outRms=${"%.2f".format(outputRms)} vs WebRTC audioLevel=${"%.4f".format(lvl)}")
                } else if (pkts > 20 && lvl >= 0.005) {
                    discordFlattenHint = false
                    setCp("CP14", "OK", "audioLevel=${"%.3f".format(lvl)} pkts=$pkts")
                }
                val bgStart = backgroundStartMs
                if (bgStart > 0L && callActive) {
                    val elapsedSec = ((System.currentTimeMillis() - bgStart) / 1000L).coerceAtLeast(0L)
                    if (pkts > bgInitialPacketsSent) {
                        setCp("CP16", "OK", "bg ${elapsedSec}s pkts=$pkts outRms=${"%.3f".format(outputRms)}")
                    } else if (elapsedSec >= 10L) {
                        setCp("CP16", "FAIL", "Stalled after ${elapsedSec}s in background")
                    }
                }
            } else if (backgroundStartMs > 0L && callActive && outputRms > 0.001f) {
                val elapsedSec = ((System.currentTimeMillis() - backgroundStartMs) / 1000L).coerceAtLeast(0L)
                setCp("CP16", "OK", "bg ${elapsedSec}s outRms=${"%.3f".format(outputRms)}")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "applyHookReportJson error: ${t.message}")
        }
        scheduleHudFlush()
    }

    @Synchronized
    fun snapshotJson(ctx: Context): String {
        val hasMic = ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        setCp("CP1", if (hasMic) "OK" else "FAIL", if (hasMic) "Granted" else "RECORD_AUDIO denied")

        val hasNotif = if (Build.VERSION.SDK_INT >= 33) {
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true
        val hasOverlay = Settings.canDrawOverlays(ctx)
        val wvPkg = try { WebViewCompat.getCurrentWebViewPackage(ctx) } catch (_: Throwable) { null }
        val wvVer = wvPkg?.versionName ?: webViewVersion
        val wvPkgName = wvPkg?.packageName ?: "unknown"
        webViewVersion = wvVer

        val cpArr = JSONArray()
        for (cp in checkpoints) {
            cpArr.put(JSONObject().apply {
                put("id", cp.id)
                put("title", cp.title)
                put("state", cp.state)
                put("reason", cp.reason)
                put("ts", cp.ts)
            })
        }

        val logArr = JSONArray()
        for (l in logs) logArr.put(l)

        val gumArr = JSONArray()
        for (g in gumConstraints) gumArr.put(g)

        return JSONObject().apply {
            put("device_model", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("android_version", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            put("webview_package", wvPkgName)
            put("webview_version", wvVer)
            put("user_agent", userAgent)
            put("preset", activePresetLabel)
            put("record_audio_granted", hasMic)
            put("post_notifications_granted", hasNotif)
            put("overlay_granted", hasOverlay)
            put("fgs_running", McBoysOverlayService.isRunning)
            put("hook_injected", hookInjected)
            put("hook_version", hookVersion)
            put("active_tier", activeTier)
            put("aec_status", aecStatus)
            put("active_input_device", activeInputDevice)
            put("engine_mode", engineModeLabel)
            put("gum_count", gumCount)
            put("audio_ctx_state", audioCtxState)
            put("audio_ctx_rate", audioCtxRate)
            put("wasm_ready", wasmReady)
            put("worklet_ready", workletReady)
            put("input_rms", inputRms.toDouble())
            put("output_rms", outputRms.toDouble())
            put("output_peak", outputPeak.toDouble())
            put("clip_count", clipCount)
            put("native_buf_fill_ms", nativeBufferFillMs.toDouble())
            put("native_underruns", nativeUnderruns)
            put("pipeline_latency_ms", pipelineLatencyMs.toDouble())
            put("discord_flatten_hint", discordFlattenHint)
            put("quiet_mic_warn", quietMicWarn)
            put("track_settings", lastTrackSettings)
            put("last_stats", lastStatsJson)
            put("gum_history", gumArr)
            put("checkpoints", cpArr)
            put("last_error", lastError)
            put("logs", logArr)
        }.toString()
    }

    @Synchronized
    fun firstFailingSummary(): String {
        for (cp in checkpoints) {
            if (cp.state == "FAIL") {
                return "${cp.id}: ${cp.reason.ifBlank { cp.title }}"
            }
        }
        return lastError.ifBlank { "Idle / Waiting for Discord voice channel" }
    }

    @Synchronized
    fun renderHudChecklistText(): String {
        val sb = StringBuilder()
        for (cp in checkpoints) {
            val icon = when (cp.state) {
                "OK" -> "● OK  "
                "FAIL" -> "✕ FAIL"
                else -> "○ IDLE"
            }
            sb.append(cp.id).append(" ").append(icon).append(" · ").append(cp.title)
            if (cp.reason.isNotBlank()) sb.append(" (").append(cp.reason).append(")")
            if (cp.ts.isNotBlank()) sb.append(" [").append(cp.ts).append("]")
            sb.append('\n')
        }
        return sb.toString().trimEnd()
    }

    @Synchronized
    fun formatReadableDump(ctx: Context, paramsJson: String): String {
        val sb = StringBuilder()
        sb.append("=== TRP / MC BOYS MIC DIAGNOSTICS ===\n")
        sb.append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n')
        sb.append("Android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
        val wvPkg = try { WebViewCompat.getCurrentWebViewPackage(ctx) } catch (_: Throwable) { null }
        sb.append("WebView: ").append(wvPkg?.packageName ?: "unknown").append(" v").append(wvPkg?.versionName ?: webViewVersion).append('\n')
        sb.append("UA: ").append(userAgent).append('\n')
        sb.append("Preset: ").append(activePresetLabel).append(" | Engine: ").append(engineModeLabel).append(" | Tier: ").append(activeTier).append('\n')
        sb.append("Input Device: ").append(activeInputDevice).append(" | AEC: ").append(aecStatus).append('\n')
        sb.append("Params JSON: ").append(paramsJson).append('\n')
        sb.append("\n--- 16-CHECKPOINT PIPELINE ---\n")
        sb.append(renderHudChecklistText()).append('\n')
        sb.append("\n--- RUNTIME TELEMETRY ---\n")
        sb.append("inRms=").append(inputRms).append(" outRms=").append(outputRms).append(" peak=").append(outputPeak).append(" clips=").append(clipCount).append('\n')
        sb.append("bufFillMs=").append(nativeBufferFillMs).append(" underruns=").append(nativeUnderruns).append(" pipelineLatencyMs=").append(pipelineLatencyMs).append('\n')
        sb.append("trackSettings=").append(lastTrackSettings).append('\n')
        sb.append("lastStats=").append(lastStatsJson).append('\n')
        sb.append("lastError=").append(lastError).append('\n')
        sb.append("\n--- LAST 20 getUserMedia CONSTRAINTS ---\n")
        if (gumConstraints.isEmpty()) sb.append("(none)\n") else for (g in gumConstraints) sb.append(g).append('\n')
        sb.append("\n--- LAST 300 LOG LINES ---\n")
        for (l in logs) sb.append(l).append('\n')
        return sb.toString()
    }
}
