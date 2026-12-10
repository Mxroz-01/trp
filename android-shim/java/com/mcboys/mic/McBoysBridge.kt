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
    @Volatile internal var cachedPresetNames: List<String> = listOf(
        "Loud", "Destroyed", "Demon", "Robot Scream", "Bass Nuke", "Total Annihilation"
    )
    @Volatile internal var discordAecEnabled: Boolean = true
    @Volatile internal var preferredMicLabel: String = ""
    @Volatile internal var volumePushToDestroyEnabled: Boolean = false
    @Volatile internal var liveInPeak: Float = 0f
    @Volatile internal var liveOutPeak: Float = 0f
    @Volatile internal var liveIsAudioActive: Boolean = false

    private var noisyReceiverRegistered = false

    external fun nativeOverlayCommand(cmd: String, value: Float)
    external fun nativeOverlayStateChanged(running: Boolean)
    external fun nativePermissionResult(mic: Boolean, notif: Boolean, overlay: Boolean, permanentlyDenied: Boolean)
    external fun nativeHeadsetDisconnected()
    external fun nativeDiscordAudioEvent(inRms: Float, outRms: Float, ready: Boolean, lastErr: String)
    external fun nativeDiscordClosed()
    external fun nativePushToDestroy(active: Boolean)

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
                if (!hasHeadsetOutput(context)) {
                    TRPLog.record("WARN", "Headset disconnected (${intent.action}) -> killing local monitor")
                    try { nativeHeadsetDisconnected() } catch (_: Throwable) {}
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
        cachedParamsJson = stateJson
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
        cachedParamsJson = stateJson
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

    @JvmStatic
    fun openDiscordWebView(ctx: Context, jsonPayload: String) {
        val app = ctx.applicationContext
        registerNoisyReceiver(app)
        try {
            val o = JSONObject(jsonPayload)
            cachedWasmB64 = o.optString("wasm_b64", cachedWasmB64)
            TRPLog.workletCode = o.optString("worklet_js", TRPLog.workletCode)
            cachedParamsJson = o.optString("params_json", cachedParamsJson)
            discordAecEnabled = o.optBoolean("aec", true)
            preferredMicLabel = o.optString("mic", "")
            volumePushToDestroyEnabled = o.optBoolean("vol_ptd", false)
            o.optJSONArray("preset_names")?.let { arr ->
                cachedPresetNames = (0 until arr.length()).map { arr.getString(it) }
            }
        } catch (t: Throwable) {
            TRPLog.record("WARN", "openDiscordWebView payload parse error: ${t.message}")
        }
        val i = Intent(app, DiscordWebViewActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        app.startActivity(i)
    }

    @JvmStatic
    fun pushDiscordParams(ctx: Context, jsonPayload: String) {
        try {
            val o = JSONObject(jsonPayload)
            cachedParamsJson = o.optString("params_json", jsonPayload)
            if (o.has("aec")) discordAecEnabled = o.optBoolean("aec", true)
            if (o.has("vol_ptd")) volumePushToDestroyEnabled = o.optBoolean("vol_ptd", false)
        } catch (_: Throwable) {
            cachedParamsJson = jsonPayload
        }
        val wv = activeDiscordWebView?.get() ?: return
        val q = JSONObject.quote(cachedParamsJson)
        val aecFlag = if (discordAecEnabled) "true" else "false"
        wv.post {
            wv.evaluateJavascript("window.__trpSetAec && window.__trpSetAec($aecFlag); window.__mcboysUpdateParams && window.__mcboysUpdateParams($q);", null)
        }
    }

    @JvmStatic
    fun listInputDevices(ctx: Context): String {
        val am = ctx.applicationContext.getSystemService(AudioManager::class.java) ?: return "[]"
        val arr = JSONArray()
        for (d in am.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
            val label = when (d.type) {
                AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Built-in Mic (${d.productName})"
                AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired Headset (${d.productName})"
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth SCO (${d.productName})"
                AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB Mic (${d.productName})"
                else -> "Mic #${d.id} (${d.productName})"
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
