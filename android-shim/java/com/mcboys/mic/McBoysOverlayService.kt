package com.mcboys.mic

import android.Manifest
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.*
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.view.*
import android.view.animation.OvershootInterpolator
import android.widget.PopupMenu
import androidx.core.content.ContextCompat
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

class McBoysOverlayService : Service() {
    companion object {
        const val ACTION_START_OVERLAY = "com.mcboys.mic.ACTION_START_OVERLAY"
        const val ACTION_STOP = "com.mcboys.mic.ACTION_STOP"
        const val ACTION_START_CALL_FGS = "com.mcboys.mic.ACTION_START_CALL_FGS"
        const val ACTION_STOP_CALL_FGS = "com.mcboys.mic.ACTION_STOP_CALL_FGS"
        const val ACTION_SYNC_STATE = "com.mcboys.mic.ACTION_SYNC_STATE"
        private const val CH_ID = "mcboys_fx_v2"
        private const val NOTIF_ID = 901

        @Volatile var isRunning = false
        @Volatile var isBubbleVisible = false
        @Volatile var instance: McBoysOverlayService? = null
    }

    private lateinit var wm: WindowManager
    private var bubbleView: BubbleView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var dropView: DropDismissView? = null
    private var dropParams: WindowManager.LayoutParams? = null
    private var panelView: OverlayPanelView? = null
    private var panelParams: WindowManager.LayoutParams? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var bubbleOverlayActive = false
    private var callFgsActive = false

    private var badness = 78
    private var fxOn = true
    private var muted = false
    private var activePresetIdx = 1
    private var username = "TRP"
    private var avatarUrl = ""
    private var accentHex = "#4DB8FF"

    private val idleFadeRunnable = Runnable {
        bubbleView?.animate()?.alpha(0.70f)?.setDuration(250)?.start()
    }

    private val meterTickRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return
            val inP = McBoysBridge.liveInPeak.coerceAtLeast(TRPLog.inputRms)
            val outP = McBoysBridge.liveOutPeak.coerceAtLeast(TRPLog.outputRms)
            bubbleView?.let {
                it.inputLevel = inP
                it.invalidate()
            }
            panelView?.updateMeters(inP, outP)
            mainHandler.postDelayed(this, 50L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START_OVERLAY
        TRPLog.record("INFO", "OverlayService command: $action")

        when (action) {
            ACTION_STOP -> {
                stopAllAndFinish()
                return START_NOT_STICKY
            }
            ACTION_STOP_CALL_FGS -> {
                callFgsActive = false
                if (!bubbleOverlayActive) {
                    stopAllAndFinish()
                } else {
                    ensureForeground()
                }
                return START_NOT_STICKY
            }
            ACTION_START_CALL_FGS -> {
                callFgsActive = true
                if (!ensureForeground()) return START_NOT_STICKY
                return START_NOT_STICKY
            }
            ACTION_SYNC_STATE -> {
                parseStateJson(intent?.getStringExtra("state_json"))
                refreshViews()
                return START_NOT_STICKY
            }
            ACTION_START_OVERLAY -> {
                if (!Settings.canDrawOverlays(this)) {
                    TRPLog.record("ERROR", "Cannot start bubble overlay: SYSTEM_ALERT_WINDOW denied")
                    if (!callFgsActive) stopSelf()
                    return START_NOT_STICKY
                }
                parseStateJson(intent?.getStringExtra("state_json"))
                if (!ensureForeground()) return START_NOT_STICKY
                bubbleOverlayActive = true
                isRunning = true
                isBubbleVisible = true
                if (bubbleView == null) createBubble()
                refreshViews()
                notifyStateToRust(true)
                mainHandler.removeCallbacks(meterTickRunnable)
                mainHandler.post(meterTickRunnable)
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun ensureForeground(): Boolean {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CH_ID, "✦·₊ 𝑻𝑹𝑷 Mic & Overlay", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val openIntent = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 10, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        val returnCallIntent = PendingIntent.getActivity(
            this,
            12,
            Intent(this, DiscordWebViewActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            11,
            Intent(this, McBoysOverlayService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val nBuilder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CH_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val stopAction = Notification.Action.Builder(
            android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
            "Stop",
            stopIntent
        ).build()
        nBuilder.setContentTitle("✦·₊ 𝑻𝑹𝑷")
            .setContentText(if (callFgsActive) "Mic live — tap Return to call" else "Floating controller active")
            .setSmallIcon(android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_btn_speak_now))
            .addAction(stopAction)
        if (callFgsActive) {
            val returnAction = Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_menu_call),
                "Return to call",
                returnCallIntent
            ).build()
            nBuilder.addAction(returnAction)
            nBuilder.setContentIntent(returnCallIntent)
        } else {
            openIntent?.let { nBuilder.setContentIntent(it) }
        }

        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (callFgsActive && !hasMic) {
            TRPLog.record("ERROR", "Blocked microphone foreground service without RECORD_AUDIO")
            stopSelf()
            return false
        }

        return try {
            val n = nBuilder.build()
            when {
                Build.VERSION.SDK_INT >= 34 -> {
                    val fgsType = if (hasMic) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    startForeground(NOTIF_ID, n, fgsType)
                }
                Build.VERSION.SDK_INT >= 30 && hasMic -> {
                    startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                }
                else -> startForeground(NOTIF_ID, n)
            }
            isRunning = true
            true
        } catch (t: Throwable) {
            TRPLog.record("ERROR", "startForeground failed: ${t.message}")
            stopSelf()
            false
        }
    }

    private fun parseStateJson(raw: String?) {
        val src = raw ?: McBoysBridge.cachedOverlayStateJson
        if (src.isBlank()) return
        try {
            val o = JSONObject(src)
            val rack = o.optJSONObject("rack") ?: o
            badness = rack.optDouble("badness", badness.toDouble()).roundToInt()
            fxOn = rack.optBoolean("fx_enabled", fxOn)
            muted = rack.optBoolean("muted", muted)
            activePresetIdx = o.optInt("active_preset", activePresetIdx)
            o.optJSONObject("profile")?.let { p ->
                username = p.optString("username", username)
                avatarUrl = p.optString("avatar_data_url", avatarUrl)
                accentHex = p.optString("accent_color", accentHex)
            }
        } catch (_: Throwable) {}
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createBubble() {
        val dm = resources.displayMetrics
        val prefs = getSharedPreferences("mcboys_ov", MODE_PRIVATE)
        val sizePx = (60 * dm.density).roundToInt()
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        val lp = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt("x", (16 * dm.density).roundToInt()).coerceIn(0, dm.widthPixels - sizePx)
            y = prefs.getInt("y", (240 * dm.density).roundToInt()).coerceIn(40, dm.heightPixels - sizePx - 60)
        }

        val logoId = resources.getIdentifier("trp_bubble_logo", "drawable", packageName).let {
            if (it != 0) it else applicationInfo.icon
        }
        val bv = BubbleView(this, logoId)
        val gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onLongPress(e: MotionEvent) {
                bv.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                showBubbleQuickMenu(bv)
            }
        })

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false

        bv.setOnTouchListener { v, e ->
            gestureDetector.onTouchEvent(e)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    mainHandler.removeCallbacks(idleFadeRunnable)
                    v.alpha = 1f
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    downX = e.rawX; downY = e.rawY
                    startX = lp.x; startY = lp.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - downX).roundToInt()
                    val dy = (e.rawY - downY).roundToInt()
                    if (abs(dx) > 10 || abs(dy) > 10) {
                        moved = true
                        showDropTarget(true)
                    }
                    lp.x = startX + dx
                    lp.y = startY + dy
                    try { wm.updateViewLayout(bv, lp) } catch (_: Throwable) {}
                    updateDropHover(lp, sizePx, dm.widthPixels, dm.heightPixels)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val overDrop = updateDropHover(lp, sizePx, dm.widthPixels, dm.heightPixels)
                    showDropTarget(false)
                    if (moved && overDrop) {
                        v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        stopAllAndFinish()
                        return@setOnTouchListener true
                    }
                    val targetX = if (lp.x + sizePx / 2 < dm.widthPixels / 2) {
                        (12 * dm.density).roundToInt()
                    } else {
                        dm.widthPixels - sizePx - (12 * dm.density).roundToInt()
                    }
                    val clampY = lp.y.coerceIn((40 * dm.density).roundToInt(), dm.heightPixels - sizePx - (40 * dm.density).roundToInt())
                    animateBubbleSnap(bv, lp, lp.x, targetX, lp.y, clampY)
                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    prefs.edit().putInt("x", targetX).putInt("y", clampY).apply()
                    scheduleIdleFade()
                    if (!moved && e.actionMasked == MotionEvent.ACTION_UP) {
                        toggleMiniPanel()
                    }
                    true
                }
                else -> false
            }
        }

        bubbleParams = lp
        bubbleView = bv
        try {
            wm.addView(bv, lp)
            scheduleIdleFade()
        } catch (t: Throwable) {
            TRPLog.record("ERROR", "wm.addView(bubble) failed: ${t.message}")
        }
    }

    private fun animateBubbleSnap(bv: BubbleView, lp: WindowManager.LayoutParams, fromX: Int, toX: Int, fromY: Int, toY: Int) {
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220L
            interpolator = OvershootInterpolator(1.1f)
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                lp.x = (fromX + (toX - fromX) * f).roundToInt()
                lp.y = (fromY + (toY - fromY) * f).roundToInt()
                try { wm.updateViewLayout(bv, lp) } catch (_: Throwable) {}
            }
            start()
        }
    }

    private fun scheduleIdleFade() {
        mainHandler.removeCallbacks(idleFadeRunnable)
        mainHandler.postDelayed(idleFadeRunnable, 3000L)
    }

    private fun showBubbleQuickMenu(anchor: View) {
        val pm = PopupMenu(this, anchor)
        pm.menu.add(0, 1, 0, "Open Control Panel")
        pm.menu.add(0, 2, 1, "Hide Bubble")
        pm.menu.add(0, 3, 2, "Stop Overlay Service")
        pm.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> toggleMiniPanel()
                2 -> hideBubbleOnly()
                3 -> stopAllAndFinish()
            }
            true
        }
        try { pm.show() } catch (_: Throwable) { toggleMiniPanel() }
    }

    private fun showDropTarget(show: Boolean) {
        if (!::wm.isInitialized) return
        if (show) {
            if (dropView != null) return
            val dm = resources.displayMetrics
            val sz = (64 * dm.density).roundToInt()
            val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
            val lp = WindowManager.LayoutParams(
                sz,
                sz,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = (dm.widthPixels - sz) / 2
                y = dm.heightPixels - sz - (72 * dm.density).roundToInt()
            }
            val dv = DropDismissView(this)
            dropParams = lp
            dropView = dv
            try { wm.addView(dv, lp) } catch (_: Throwable) {}
        } else {
            dropView?.let { try { wm.removeViewImmediate(it) } catch (_: Throwable) {} }
            dropView = null
            dropParams = null
        }
    }

    private fun updateDropHover(bLp: WindowManager.LayoutParams, bubbleSz: Int, w: Int, h: Int): Boolean {
        val dLp = dropParams ?: return false
        val dv = dropView ?: return false
        val bx = bLp.x + bubbleSz * 0.5
        val by = bLp.y + bubbleSz * 0.5
        val dx = dLp.x + dLp.width * 0.5
        val dy = dLp.y + dLp.height * 0.5
        val threshold = 76 * resources.displayMetrics.density
        val hit = hypot(bx - dx, by - dy) <= threshold
        dv.highlighted = hit
        return hit
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun toggleMiniPanel() {
        panelView?.let { closeMiniPanel(it); return }
        val dm = resources.displayMetrics
        val panelW = min((320 * dm.density).roundToInt(), (dm.widthPixels * 0.86).roundToInt())
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        if (Build.VERSION.SDK_INT >= 31) {
            flags = flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
        }

        val bLp = bubbleParams
        val openLeft = if (bLp != null) bLp.x > dm.widthPixels / 2 else false
        val targetX = if (bLp != null) {
            if (openLeft) (bLp.x - panelW - (10 * dm.density).roundToInt()).coerceAtLeast((12 * dm.density).roundToInt())
            else (bLp.x + (bLp.width) + (10 * dm.density).roundToInt()).coerceAtMost(dm.widthPixels - panelW - (12 * dm.density).roundToInt())
        } else (dm.widthPixels - panelW) / 2
        val targetY = (bLp?.y ?: (120 * dm.density).roundToInt()).coerceIn((36 * dm.density).roundToInt(), (dm.heightPixels * 0.45f).roundToInt())

        val lp = WindowManager.LayoutParams(
            panelW,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = targetX
            y = targetY
            if (Build.VERSION.SDK_INT >= 31) {
                blurBehindRadius = (18 * dm.density).roundToInt()
            }
        }

        val pv = OverlayPanelView(
            context = this,
            onClose = { panelView?.let { closeMiniPanel(it) } },
            onBadness = { v ->
                badness = v
                try { McBoysBridge.nativeOverlayCommand("badness", v.toFloat()) } catch (_: Throwable) {}
                refreshViews()
            },
            onPreset = { idx ->
                activePresetIdx = idx
                try { McBoysBridge.nativeOverlayCommand("preset", idx.toFloat()) } catch (_: Throwable) {}
                refreshViews()
            },
            onToggleFx = {
                fxOn = !fxOn
                try { McBoysBridge.nativeOverlayCommand("fx", if (fxOn) 1f else 0f) } catch (_: Throwable) {}
                refreshViews()
            },
            onToggleMute = {
                muted = !muted
                try { McBoysBridge.nativeOverlayCommand("mute", if (muted) 1f else 0f) } catch (_: Throwable) {}
                refreshViews()
            },
            onOpenApp = {
                panelView?.let { closeMiniPanel(it) }
                packageManager.getLaunchIntentForPackage(packageName)?.let {
                    it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    startActivity(it)
                }
            },
            onHideBubble = { hideBubbleOnly() }
        )

        pv.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_OUTSIDE) {
                panelView?.let { closeMiniPanel(it) }
                false
            } else {
                false
            }
        }

        panelParams = lp
        panelView = pv
        refreshViews()
        try {
            wm.addView(pv, lp)
            pv.scaleX = 0.86f
            pv.scaleY = 0.86f
            pv.alpha = 0f
            pv.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(180L).setInterpolator(OvershootInterpolator(1.05f)).start()
        } catch (t: Throwable) {
            TRPLog.record("ERROR", "wm.addView(panel) failed: ${t.message}")
            panelView = null
        }
    }

    private fun closeMiniPanel(pv: OverlayPanelView) {
        panelView = null
        panelParams = null
        pv.animate().scaleX(0.88f).scaleY(0.88f).alpha(0f).setDuration(120L).withEndAction {
            if (::wm.isInitialized) {
                try { wm.removeViewImmediate(pv) } catch (_: Throwable) {}
            }
        }.start()
    }

    private fun refreshViews() {
        val accInt = try { Color.parseColor(accentHex) } catch (_: Throwable) { Color.parseColor("#FF4DB8FF") }
        bubbleView?.let {
            it.accentColor = accInt
            it.fxOn = fxOn
            it.muted = muted
            it.invalidate()
        }
        panelView?.applyState(username, avatarUrl, accentHex, badness, activePresetIdx, fxOn, muted, McBoysBridge.liveIsAudioActive || TRPLog.wasmReady)
    }

    private fun hideBubbleOnly() {
        bubbleOverlayActive = false
        isBubbleVisible = false
        panelView?.let { closeMiniPanel(it) }
        bubbleView?.let {
            if (::wm.isInitialized) {
                try { wm.removeViewImmediate(it) } catch (_: Throwable) {}
            }
            bubbleView = null
        }
        notifyStateToRust(false)
        if (!callFgsActive) {
            stopAllAndFinish()
        }
    }

    private fun stopAllAndFinish() {
        TRPLog.record("INFO", "Stopping overlay & foreground service")
        bubbleOverlayActive = false
        callFgsActive = false
        isBubbleVisible = false
        isRunning = false
        mainHandler.removeCallbacks(idleFadeRunnable)
        mainHandler.removeCallbacks(meterTickRunnable)
        showDropTarget(false)
        panelView?.let { if (::wm.isInitialized) try { wm.removeViewImmediate(it) } catch (_: Throwable) {}; panelView = null }
        bubbleView?.let { if (::wm.isInitialized) try { wm.removeViewImmediate(it) } catch (_: Throwable) {}; bubbleView = null }
        notifyStateToRust(false)
        try {
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
            else @Suppress("DEPRECATION") stopForeground(true)
        } catch (_: Throwable) {}
        stopSelf()
    }

    private fun notifyStateToRust(running: Boolean) {
        try {
            McBoysBridge.nativeOverlayStateChanged(running)
        } catch (_: Throwable) {}
        if (Build.VERSION.SDK_INT >= 24) {
            try {
                TileService.requestListeningState(this, ComponentName(this, McBoysTileService::class.java))
            } catch (_: Throwable) {}
        }
    }

    override fun onDestroy() {
        instance = null
        isRunning = false
        isBubbleVisible = false
        mainHandler.removeCallbacksAndMessages(null)
        if (::wm.isInitialized) {
            dropView?.let { try { wm.removeViewImmediate(it) } catch (_: Throwable) {} }
            panelView?.let { try { wm.removeViewImmediate(it) } catch (_: Throwable) {} }
            bubbleView?.let { try { wm.removeViewImmediate(it) } catch (_: Throwable) {} }
        }
        dropView = null
        panelView = null
        bubbleView = null
        notifyStateToRust(false)
        super.onDestroy()
    }
}

class McBoysTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        qsTile?.let { t ->
            t.state = if (McBoysOverlayService.isBubbleVisible) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            t.updateTile()
        }
    }

    override fun onClick() {
        val next = !McBoysOverlayService.isBubbleVisible
        if (next) {
            McBoysBridge.startOverlay(this, McBoysBridge.cachedOverlayStateJson)
        } else {
            McBoysBridge.stopOverlay(this)
        }
        qsTile?.let { t ->
            t.state = if (next) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            t.updateTile()
        }
    }
}
