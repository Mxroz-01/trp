package com.mcboys.mic

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import android.webkit.WebView
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.lang.ref.WeakReference

object McBoysBridge {
    internal var activeDiscordWebView: WeakReference<WebView>? = null
    internal var cachedWasmB64: String = ""
    internal var cachedParamsJson: String = "{}"
    internal var cachedOverlayStateJson: String = "{}"
    @Volatile internal var cachedPresetNames: List<String> = listOf(
        "Loud", "Destroyed", "Demon", "Robot Scream", "Bass Nuke", "Total Annihilation"
    )
    @Volatile internal var discordAecEnabled: Boolean = true
    @Volatile internal var discordAecMode: String = "auto"
    @Volatile internal var micEngine: String = "auto"
    @Volatile internal var allowCleanOnFail: Boolean = false
    @Volatile internal var forceWasmFail: Boolean = false
    @Volatile internal var forcePhoneMicWithBt: Boolean = true
    @Volatile internal var pipInCall: Boolean = true
    @Volatile internal var activeWebMode: String = "discord"

    @Volatile internal var preferredMicLabel: String = ""
    @Volatile internal var volumePushToDestroyEnabled: Boolean = false
    @Volatile internal var liveInPeak: Float = 0f
    @Volatile internal var liveOutPeak: Float = 0f
    @Volatile internal var liveIsAudioActive: Boolean = false

    private var noisyReceiverRegistered = false
    private var wifiLock: WifiManager.WifiLock? = null

    external fun nativeOverlayCommand(cmd: String, value: Float)
    external fun nativeOverlayStateChanged(running: Boolean)
    external fun nativePermissionResult(mic: Boolean, notif: Boolean, overlay: Boolean, permanentlyDenied: Boolean)
    external fun nativeHeadsetDisconnected()
    external fun nativeAudioRouteChanged()
    external fun nativeDiscordAudioEvent(inRms: Float, outRms: Float, ready: Boolean, lastErr: String)
    external fun nativeDiscordClosed()
    external fun nativePushToDestroy(active: Boolean)
    external fun nativeStartFeed(): Boolean
    external fun nativeStopFeed()
    external fun nativePullPcmB64(maxSamples: Int): String

    @JvmStatic
    fun registerNoisyReceiver(ctx: Context) {
        if (noisyReceiverRegistered) return
        noisyReceiverRegistered = true
        val app = ctx.applicationContext
        val filter = IntentFilter().apply {
            addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            addAction(BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED)
            addAction(Intent.ACTION_HEADSET_PLUG)
        }
        val rx = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val hasHs = hasHeadsetOutput(context)
                if (!hasHs) {
                    TRPLog.record("WARN", "Headset disconnected (${intent.action}) -> killing local monitor")
                    try { nativeHeadsetDisconnected() } catch (_: Throwable) {}
                } else {
                    TRPLog.record("INFO", "Audio route changed (${intent.action}), headset=$hasHs")
                    try { nativeAudioRouteChanged() } catch (_: Throwable) {}
                }
                if (discordAecMode == "auto") {
                    discordAecEnabled = !hasHs
                }
                if (forcePhoneMicWithBt) {
                    setCommunicationBluetoothBypass(context, true)
                }
                TRPLog.aecStatus = when (discordAecMode) {
                    "on" -> "manual-ON"
                    "off" -> "manual-OFF"
                    else -> if (hasHs) "auto-OFF (headset)" else "auto-ON (speaker)"
                }
                TRPLog.activeInputDevice = getActiveInputDeviceName(context)
                val wv = activeDiscordWebView?.get()
                if (wv != null) {
                    val aecVal = if (discordAecEnabled) "true" else "false"
                    val labelQ = JSONObject.quote(TRPLog.aecStatus)
                    wv.post {
                        wv.evaluateJavascript("window.__trpSetAec && window.__trpSetAec($aecVal, $labelQ);", null)
                    }
                }
            }
        }
        ContextCompat.registerReceiver(app, rx, filter, ContextCompat.RECEIVER_EXPORTED)
    }

    @JvmStatic
    fun requestPermissions(ctx: Context, wantOverlay: Boolean) {
        registerNoisyReceiver(ctx)
        PermissionActivity.launch(ctx.applicationContext, wantOverlay)
    }

    @JvmStatic
    fun openAppSettings(ctx: Context) {
        PermissionActivity.openAppSettings(ctx.applicationContext)
    }

    @JvmStatic
    fun startOverlay(ctx: Context, stateJson: String) {
        val app = ctx.applicationContext
        registerNoisyReceiver(app)
        if (!Settings.canDrawOverlays(app)) {
            TRPLog.record("WARN", "SYSTEM_ALERT_WINDOW missing -> opening permission screen")
            PermissionActivity.launch(app, wantOverlay = true)
            try { nativeOverlayStateChanged(false) } catch (_: Throwable) {}
            return
        }
        cachedOverlayStateJson = stateJson
        val i = Intent(app, McBoysOverlayService::class.java).apply {
            action = McBoysOverlayService.ACTION_START_OVERLAY
            putExtra("state_json", stateJson)
        }
        ContextCompat.startForegroundService(app, i)
    }

    @JvmStatic
    fun stopOverlay(ctx: Context) {
        val app = ctx.applicationContext
        if (McBoysOverlayService.isRunning) {
            app.startService(Intent(app, McBoysOverlayService::class.java).apply {
                action = McBoysOverlayService.ACTION_STOP
            })
        } else {
            try { nativeOverlayStateChanged(false) } catch (_: Throwable) {}
        }
    }

    @JvmStatic
    fun syncOverlayState(ctx: Context, stateJson: String) {
        cachedOverlayStateJson = stateJson
        if (McBoysOverlayService.isRunning) {
            ctx.applicationContext.startService(Intent(ctx.applicationContext, McBoysOverlayService::class.java).apply {
                action = McBoysOverlayService.ACTION_SYNC_STATE
                putExtra("state_json", stateJson)
            })
        }
    }

    @JvmStatic
    fun updateTelemetry(inPeak: Float, outPeak: Float, isLive: Boolean) {
        liveInPeak = inPeak
        liveOutPeak = outPeak
        liveIsAudioActive = isLive
        if (TRPLog.engineModeLabel.contains("native", ignoreCase = true) || TRPLog.engineModeLabel.contains("udp", ignoreCase = true)) {
            TRPLog.inputRms = inPeak
            TRPLog.outputRms = outPeak
            TRPLog.outputPeak = outPeak
        }
    }

    @JvmStatic
    fun startCallService(ctx: Context) {
        val app = ctx.applicationContext
        if (ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            ContextCompat.startForegroundService(app, Intent(app, McBoysOverlayService::class.java).apply {
                action = McBoysOverlayService.ACTION_START_CALL_FGS
            })
        }
    }

    @JvmStatic
    fun stopCallService(ctx: Context) {
        val app = ctx.applicationContext
        if (McBoysOverlayService.isRunning) {
            app.startService(Intent(app, McBoysOverlayService::class.java).apply {
                action = McBoysOverlayService.ACTION_STOP_CALL_FGS
            })
        }
    }

    private fun parseWebPayload(jsonPayload: String) {
        try {
            val o = JSONObject(jsonPayload)
            activeWebMode = o.optString("mode", "discord")
            cachedWasmB64 = o.optString("wasm_b64", cachedWasmB64)
            TRPLog.workletCode = o.optString("worklet_js", TRPLog.workletCode)
            TRPLog.pcmWorkletCode = o.optString("pcm_worklet_js", TRPLog.pcmWorkletCode)
            cachedParamsJson = o.optString("params_json", cachedParamsJson)
            discordAecEnabled = o.optBoolean("aec", true)
            discordAecMode = o.optString("aec_mode", "auto")
            micEngine = o.optString("mic_engine", "auto")
            allowCleanOnFail = o.optBoolean("allow_clean_on_fail", false)
            forceWasmFail = o.optBoolean("force_wasm_fail", false)
            forcePhoneMicWithBt = o.optBoolean("force_bt_bypass", true)
            pipInCall = o.optBoolean("pip_in_call", true)
            preferredMicLabel = o.optString("mic", "")
            volumePushToDestroyEnabled = o.optBoolean("vol_ptd", false)
            o.optJSONArray("preset_names")?.let { arr ->
                cachedPresetNames = (0 until arr.length()).map { arr.getString(it) }
            }
        } catch (t: Throwable) {
            TRPLog.record("WARN", "WebView payload parse error: ${t.message}")
        }
    }

    @JvmStatic
    fun openDiscordWebView(ctx: Context, jsonPayload: String) {
        val app = ctx.applicationContext
        registerNoisyReceiver(app)
        parseWebPayload(jsonPayload)
        activeWebMode = "discord"
        val i = Intent(app, DiscordWebViewActivity::class.java)
            .putExtra("mode", "discord")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        app.startActivity(i)
    }

    @JvmStatic
    fun openSelfTestWebView(ctx: Context, jsonPayload: String) {
        val app = ctx.applicationContext
        registerNoisyReceiver(app)
        parseWebPayload(jsonPayload)
        activeWebMode = "selftest"
        val i = Intent(app, DiscordWebViewActivity::class.java)
            .putExtra("mode", "selftest")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        app.startActivity(i)
    }

    @JvmStatic
    fun pushDiscordParams(ctx: Context, jsonPayload: String) {
        try {
            val o = JSONObject(jsonPayload)
            cachedParamsJson = o.optString("params_json", jsonPayload)
            if (o.has("aec")) discordAecEnabled = o.optBoolean("aec", true)
            if (o.has("aec_mode")) discordAecMode = o.optString("aec_mode", discordAecMode)
            if (o.has("vol_ptd")) volumePushToDestroyEnabled = o.optBoolean("vol_ptd", false)
            if (o.has("mic_engine")) micEngine = o.optString("mic_engine", micEngine)
            if (o.has("allow_clean_on_fail")) allowCleanOnFail = o.optBoolean("allow_clean_on_fail", false)
            if (o.has("force_wasm_fail")) forceWasmFail = o.optBoolean("force_wasm_fail", false)
            if (o.has("force_bt_bypass")) forcePhoneMicWithBt = o.optBoolean("force_bt_bypass", true)
            if (o.has("pip_in_call")) pipInCall = o.optBoolean("pip_in_call", true)
        } catch (_: Throwable) {
            cachedParamsJson = jsonPayload
        }
        val hasHs = hasHeadsetOutput(ctx)
        TRPLog.aecStatus = when (discordAecMode) {
            "on" -> "manual-ON"
            "off" -> "manual-OFF"
            else -> if (hasHs) "auto-OFF (headset)" else "auto-ON (speaker)"
        }
        val wv = activeDiscordWebView?.get() ?: return
        val q = JSONObject.quote(cachedParamsJson)
        val aecFlag = if (discordAecEnabled) "true" else "false"
        val labelQ = JSONObject.quote(TRPLog.aecStatus)
        val allowQ = if (allowCleanOnFail) "true" else "false"
        val forceFailQ = if (forceWasmFail) "true" else "false"
        val engQ = JSONObject.quote(micEngine)
        wv.post {
            wv.evaluateJavascript(
                "window.__trpSetAec && window.__trpSetAec($aecFlag, $labelQ);" +
                    "window.__trpSetPolicy && window.__trpSetPolicy($engQ, $allowQ, $forceFailQ);" +
                    "window.__mcboysUpdateParams && window.__mcboysUpdateParams($q);",
                null
            )
        }
    }

    @JvmStatic
    fun setCommunicationBluetoothBypass(ctx: Context, bypassBt: Boolean) {
        forcePhoneMicWithBt = bypassBt
        val am = ctx.applicationContext.getSystemService(AudioManager::class.java) ?: return
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                val devs = am.availableCommunicationDevices
                val hasBtSco = devs.any {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }
                if (bypassBt && hasBtSco) {
                    val nonSco = devs.firstOrNull { d ->
                        d.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                            d.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                            d.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                            d.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                    } ?: devs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
                    if (nonSco != null) {
                        val ok = am.setCommunicationDevice(nonSco)
                        TRPLog.record("INFO", "BT SCO bypass API31+: route=${nonSco.productName} type=${nonSco.type} ok=$ok")
                    }
                } else if (am.communicationDevice != null) {
                    am.clearCommunicationDevice()
                    TRPLog.record("INFO", "Cleared communication device override (hasBtSco=$hasBtSco)")
                }
            } else {
                @Suppress("DEPRECATION")
                if (bypassBt && am.isBluetoothScoOn) {
                    am.stopBluetoothSco()
                    am.isBluetoothScoOn = false
                    TRPLog.record("INFO", "Stopped legacy Bluetooth SCO to preserve phone mic quality")
                }
            }
        } catch (t: Throwable) {
            TRPLog.record("WARN", "setCommunicationBluetoothBypass failed: ${t.message}")
        }
        TRPLog.activeInputDevice = getActiveInputDeviceName(ctx)
    }

    @JvmStatic
    fun setWifiLock(ctx: Context, enable: Boolean) {
        try {
            val wm = ctx.applicationContext.getSystemService(WifiManager::class.java) ?: return
            if (enable) {
                if (wifiLock == null) {
                    val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else @Suppress("DEPRECATION") WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    @Suppress("DEPRECATION")
                    wifiLock = wm.createWifiLock(mode, "mcboys:udp_relay").apply { setReferenceCounted(false) }
                }
                if (wifiLock?.isHeld == false) {
                    wifiLock?.acquire()
                    TRPLog.record("INFO", "Acquired low-latency Wi-Fi lock for UDP relay")
                }
            } else {
                if (wifiLock?.isHeld == true) {
                    wifiLock?.release()
                    TRPLog.record("INFO", "Released Wi-Fi lock")
                }
            }
        } catch (t: Throwable) {
            TRPLog.record("WARN", "Wi-Fi lock toggle failed: ${t.message}")
        }
    }

    @JvmStatic
    fun getActiveInputDeviceName(ctx: Context): String {
        val am = ctx.applicationContext.getSystemService(AudioManager::class.java) ?: return "Unknown"
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val active = am.activeRecordingConfigurations.firstOrNull()?.audioDevice
                if (active != null) {
                    return "${deviceTypeLabel(active.type)}: ${active.productName} [id:${active.id}]"
                }
            }
            if (Build.VERSION.SDK_INT >= 31) {
                am.communicationDevice?.let { d ->
                    return "Comm: ${deviceTypeLabel(d.type)} (${d.productName})"
                }
            }
            val firstIn = am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull()
            if (firstIn != null) {
                return "${deviceTypeLabel(firstIn.type)} (${firstIn.productName})"
            }
        } catch (_: Throwable) {}
        return "Built-in Mic (Default)"
    }

    private fun deviceTypeLabel(t: Int): String = when (t) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Phone Mic"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired Headset Mic"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth SCO Mic"
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB Mic"
        else -> "Mic #$t"
    }

    @JvmStatic
    fun logNativeLine(ctx: Context, msg: String) {
        val _ignored = ctx
        TRPLog.record("INFO", msg)
    }

    @JvmStatic
    fun listInputDevices(ctx: Context): String {
        val am = ctx.applicationContext.getSystemService(AudioManager::class.java) ?: return "[]"
        val arr = JSONArray()
        for (d in am.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
            val label = when (d.type) {
                AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Built-in Mic (${d.productName}) [id:${d.id}]"
                AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired Headset (${d.productName}) [id:${d.id}]"
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth SCO (${d.productName}) [id:${d.id}]"
                AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB Mic (${d.productName}) [id:${d.id}]"
                else -> "Mic (${d.productName}) [id:${d.id}]"
            }
            arr.put(label)
        }
        return arr.toString()
    }

    @JvmStatic
    fun hasHeadsetOutput(ctx: Context): Boolean {
        val am = ctx.applicationContext.getSystemService(AudioManager::class.java) ?: return false
        for (d in am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            val isBleHeadset = Build.VERSION.SDK_INT >= 31 && d.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            val isUsbHeadset = Build.VERSION.SDK_INT >= 26 && d.type == AudioDeviceInfo.TYPE_USB_HEADSET
            if (d.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                d.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                d.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                d.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                d.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                isUsbHeadset ||
                isBleHeadset
            ) {
                return true
            }
        }
        return false
    }

    @JvmStatic
    fun getDiagnosticsJson(ctx: Context): String = TRPLog.snapshotJson(ctx.applicationContext)
}
