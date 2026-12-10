package com.mcboys.mic

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class PermissionActivity : Activity() {
    companion object {
        const val EXTRA_WANT_OVERLAY = "want_overlay"
        private const val REQ_CODE = 4041
        private const val REQ_OVERLAY = 4042

        fun launch(ctx: Context, wantOverlay: Boolean) {
            val app = ctx.applicationContext
            val i = Intent(app, PermissionActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(EXTRA_WANT_OVERLAY, wantOverlay)
            }
            app.startActivity(i)
        }

        fun openAppSettings(ctx: Context) {
            val app = ctx.applicationContext
            val i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${app.packageName}")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            app.startActivity(i)
        }
    }

    private var wantOverlay = false
    private var launchedOverlaySettings = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        wantOverlay = intent?.getBooleanExtra(EXTRA_WANT_OVERLAY, false) ?: false
        checkAndRequestRuntime()
    }

    private fun checkAndRequestRuntime() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed += Manifest.permission.RECORD_AUDIO
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }

        if (needed.isNotEmpty()) {
            TRPLog.record("INFO", "Requesting runtime permissions: ${needed.joinToString()}")
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), REQ_CODE)
        } else {
            maybeRequestOverlayThenFinish()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CODE) {
            maybeRequestOverlayThenFinish()
        }
    }

    private fun maybeRequestOverlayThenFinish() {
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (wantOverlay && hasMic && !Settings.canDrawOverlays(this) && !launchedOverlaySettings) {
            launchedOverlaySettings = true
            TRPLog.record("INFO", "Opening SYSTEM_ALERT_WINDOW permission settings")
            try {
                val i = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                @Suppress("DEPRECATION")
                startActivityForResult(i, REQ_OVERLAY)
                return
            } catch (t: Throwable) {
                TRPLog.record("ERROR", "Failed to open overlay permission: ${t.message}")
            }
        }
        deliverAndFinish()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_OVERLAY) {
            deliverAndFinish()
        }
    }

    private fun deliverAndFinish() {
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val hasNotif = if (Build.VERSION.SDK_INT >= 33) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true
        val hasOverlay = Settings.canDrawOverlays(this)
        val permDenied = !hasMic && !ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.RECORD_AUDIO)

        TRPLog.setCp("CP1", if (hasMic) "OK" else "FAIL", if (hasMic) "Granted" else if (permDenied) "Permanently denied" else "Denied")
        TRPLog.record("INFO", "Permission result: mic=$hasMic notif=$hasNotif overlay=$hasOverlay deniedForever=$permDenied")
        try {
            McBoysBridge.nativePermissionResult(hasMic, hasNotif, hasOverlay, permDenied)
        } catch (t: Throwable) {
            TRPLog.record("ERROR", "nativePermissionResult failed: ${t.message}")
        }
        finish()
    }
}
