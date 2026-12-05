package com.yoav.zenlock.ui

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.NotificationManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CountDownTimer
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.yoav.zenlock.R
import com.yoav.zenlock.data.LockManager
import com.yoav.zenlock.receiver.LockDeviceAdminReceiver
import com.yoav.zenlock.service.LockAccessibilityService
import com.yoav.zenlock.service.LockForegroundService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var etHours: EditText
    private lateinit var etMinutes: EditText
    private lateinit var etSeconds: EditText
    private lateinit var btnStartLock: TextView
    private lateinit var btnWhitelist: TextView
    private lateinit var presetButtons: List<TextView>
    private lateinit var layoutGraceCancel: LinearLayout
    private lateinit var tvGraceCountdown: TextView
    private lateinit var btnCancelGrace: TextView

    private lateinit var permAccessibility: TextView
    private lateinit var permDeviceAdmin: TextView
    private lateinit var permOverlay: TextView
    private lateinit var permDnd: TextView
    private lateinit var permNotifListener: TextView
    private lateinit var permWriteSettings: TextView
    private lateinit var permBattery: TextView
    private lateinit var permPostNotif: TextView

    private var graceTimer: CountDownTimer? = null
    private var activeDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (LockManager.isLocked(this)) {
            openLockScreenAndFinish()
            return
        }

        LockManager.ensureDefaultWhitelist(this)
        setContentView(R.layout.activity_main)
        InsetsUtil.applySystemBarPadding(this, findViewById(R.id.rootMainScroll), includeIme = true)

        etHours = findViewById(R.id.etHours)
        etMinutes = findViewById(R.id.etMinutes)
        etSeconds = findViewById(R.id.etSeconds)
        btnStartLock = findViewById(R.id.btnStartLock)
        btnWhitelist = findViewById(R.id.btnWhitelist)
        layoutGraceCancel = findViewById(R.id.layoutGraceCancel)
        tvGraceCountdown = findViewById(R.id.tvGraceCountdown)
        btnCancelGrace = findViewById(R.id.btnCancelGrace)

        permAccessibility = findViewById(R.id.permAccessibility)
        permDeviceAdmin = findViewById(R.id.permDeviceAdmin)
        permOverlay = findViewById(R.id.permOverlay)
        permDnd = findViewById(R.id.permDnd)
        permNotifListener = findViewById(R.id.permNotifListener)
        permWriteSettings = findViewById(R.id.permWriteSettings)
        permBattery = findViewById(R.id.permBattery)
        permPostNotif = findViewById(R.id.permPostNotif)

        if (savedInstanceState == null) {
            val lastSec = LockManager.getLastDurationMs(this) / 1000L
            setTimerFields(
                (lastSec / 3600L).toInt(),
                ((lastSec % 3600L) / 60L).toInt(),
                (lastSec % 60L).toInt()
            )
        }

        val btn30m = findViewById<TextView>(R.id.btnPreset30m)
        val btn1h = findViewById<TextView>(R.id.btnPreset1h)
        val btn3h = findViewById<TextView>(R.id.btnPreset3h)
        val btn8h = findViewById<TextView>(R.id.btnPreset8h)
        presetButtons = listOf(btn30m, btn1h, btn3h, btn8h)

        btn30m.setOnClickListener { setTimerFields(0, 30, 0) }
        btn1h.setOnClickListener { setTimerFields(1, 0, 0) }
        btn3h.setOnClickListener { setTimerFields(3, 0, 0) }
        btn8h.setOnClickListener { setTimerFields(8, 0, 0) }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (graceTimer != null) {
                    cancelGraceCountdown()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        btnWhitelist.setOnClickListener {
            if (!LockManager.isLocked(this) && graceTimer == null) {
                startActivity(Intent(this, WhitelistActivity::class.java))
            }
        }

        btnStartLock.setOnClickListener { onStartLockClicked() }
        btnCancelGrace.setOnClickListener { cancelGraceCountdown() }

        setupPermissionClicks()
    }

    override fun onResume() {
        super.onResume()
        if (LockManager.isLocked(this)) {
            openLockScreenAndFinish()
            return
        }
        LockManager.ensureDefaultWhitelist(this)
        refreshPermissionsUi()
    }

    override fun onDestroy() {
        graceTimer?.cancel()
        activeDialog?.dismiss()
        activeDialog = null
        super.onDestroy()
    }

    private fun openLockScreenAndFinish() {
        activeDialog?.dismiss()
        activeDialog = null
        startActivity(Intent(this, LockScreenActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        })
        finish()
    }

    private fun setTimerFields(h: Int, m: Int, s: Int) {
        etHours.setText(String.format(Locale.US, "%02d", h))
        etMinutes.setText(String.format(Locale.US, "%02d", m))
        etSeconds.setText(String.format(Locale.US, "%02d", s))
    }

    private fun hideKeyboard() {
        try {
            val view = currentFocus ?: window.decorView
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(view.windowToken, 0)
        } catch (_: Exception) {
        }
    }

    private fun onStartLockClicked() {
        hideKeyboard()

        if (!isAccessibilityEnabled()) {
            Toast.makeText(this, "חובה להפעיל קודם שירות נגישות (Accessibility)", Toast.LENGTH_LONG).show()
            return
        }

        val h = etHours.text.toString().toIntOrNull() ?: 0
        val m = etMinutes.text.toString().toIntOrNull() ?: 0
        val s = etSeconds.text.toString().toIntOrNull() ?: 0

        if (h < 0 || m < 0 || m > 59 || s < 0 || s > 59) {
            Toast.makeText(this, "הזן ערכים תקינים (דקות ושניות בין 0 ל-59)", Toast.LENGTH_SHORT).show()
            return
        }

        val totalMs = ((h * 3600L) + (m * 60L) + s) * 1000L
        if (totalMs <= 0L) {
            Toast.makeText(this, "הזן משך נעילה גדול מ-0 שניות", Toast.LENGTH_SHORT).show()
            return
        }

        if (totalMs > LockManager.MAX_LOCK_DURATION_MS) {
            Toast.makeText(this, "מגבלת בטיחות: לא ניתן לנעול ליותר מ-24 שעות", Toast.LENGTH_LONG).show()
            setTimerFields(24, 0, 0)
            return
        }

        val missingImportant = mutableListOf<String>()
        if (!isDeviceAdminEnabled()) missingImportant.add("מנהל מכשיר (מניעת הסרה)")
        if (!Settings.canDrawOverlays(this)) missingImportant.add("תצוגה מעל אפליקציות")
        if (!isDndGranted()) missingImportant.add("גישת 'נא לא להפריע' (השתקת התראות)")
        if (!isNotificationListenerEnabled()) missingImportant.add("גישה להתראות (ניקוי התראות)")

        val unlockTimeStr = SimpleDateFormat("HH:mm (dd/MM)", Locale.getDefault())
            .format(Date(System.currentTimeMillis() + totalMs))

        val warningText = if (missingImportant.isNotEmpty()) {
            "\n\nשימו לב — חסרות ההרשאות הבאות:\n• " + missingImportant.joinToString("\n• ")
        } else {
            ""
        }

        activeDialog?.dismiss()
        activeDialog = MaterialAlertDialogBuilder(this)
            .setTitle("אישור הפעלת נעילה")
            .setMessage(
                "הטלפון יינעל למשך ${LockManager.formatDuration(totalMs)}.\n" +
                    "זמן שחרור משוער: $unlockTimeStr.\n\n" +
                    "לאחר 10 שניות החרטה לא ניתן יהיה לפתוח את הנעילה או להסיר את האפליקציה עד סיום הטיימר." +
                    warningText +
                    "\n\nלהמשיך?"
            )
            .setPositiveButton("כן, התחל") { _, _ ->
                startGraceCountdown(totalMs)
            }
            .setNegativeButton("ביטול", null)
            .show()
    }

    private fun setInputsInteractive(enabled: Boolean) {
        val alpha = if (enabled) 1.0f else 0.4f
        btnStartLock.isEnabled = enabled
        btnStartLock.alpha = alpha
        btnWhitelist.isEnabled = enabled
        btnWhitelist.alpha = alpha
        etHours.isEnabled = enabled
        etMinutes.isEnabled = enabled
        etSeconds.isEnabled = enabled
        presetButtons.forEach {
            it.isEnabled = enabled
            it.alpha = alpha
        }
    }

    private fun startGraceCountdown(durationMs: Long) {
        graceTimer?.cancel()
        setInputsInteractive(false)
        layoutGraceCancel.visibility = View.VISIBLE

        graceTimer = object : CountDownTimer(10_000L, 1000L) {
            override fun onTick(millisUntilFinished: Long) {
                val sec = ((millisUntilFinished + 999L) / 1000L).coerceAtLeast(1L)
                tvGraceCountdown.text = "הנעילה הקשיחה תתחיל בעוד $sec שניות..."
            }

            override fun onFinish() {
                graceTimer = null
                layoutGraceCancel.visibility = View.GONE
                setInputsInteractive(true)
                engageHardLock(durationMs)
            }
        }.start()
    }

    private fun cancelGraceCountdown() {
        graceTimer?.cancel()
        graceTimer = null
        layoutGraceCancel.visibility = View.GONE
        setInputsInteractive(true)
        Toast.makeText(this, "הנעילה בוטלה", Toast.LENGTH_SHORT).show()
    }

    private fun engageHardLock(durationMs: Long) {
        if (LockManager.startLock(this, durationMs)) {
            try {
                LockForegroundService.start(this)
            } catch (_: Exception) {
            }
            openLockScreenAndFinish()
        }
    }

    private fun safeStartActivity(primary: Intent, fallback: Intent? = null) {
        try {
            startActivity(primary)
        } catch (_: Exception) {
            if (fallback != null) {
                try {
                    startActivity(fallback)
                    return
                } catch (_: Exception) {
                }
            }
            Toast.makeText(this, "לא ניתן לפתוח את מסך ההגדרות במכשיר זה", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setupPermissionClicks() {
        permAccessibility.setOnClickListener {
            safeStartActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        permDeviceAdmin.setOnClickListener {
            val comp = ComponentName(this, LockDeviceAdminReceiver::class.java)
            val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, comp)
                putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, "מונע הסרה של Peace בזמן שהטלפון נעול.")
            }
            safeStartActivity(intent)
        }
        permOverlay.setOnClickListener {
            safeStartActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")),
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
            )
        }
        permDnd.setOnClickListener {
            safeStartActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
        }
        permNotifListener.setOnClickListener {
            safeStartActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        permWriteSettings.setOnClickListener {
            safeStartActivity(
                Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName")),
                Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS)
            )
        }
        permBattery.setOnClickListener {
            safeStartActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")),
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            )
        }
        permPostNotif.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED
                val requestedBefore = LockManager.wasNotifPermissionRequested(this)
                if (granted || (requestedBefore &&
                        !ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.POST_NOTIFICATIONS))
                ) {
                    val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                        putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                    }
                    safeStartActivity(intent)
                } else {
                    LockManager.markNotifPermissionRequested(this)
                    ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
                }
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshPermissionsUi()
    }

    private fun refreshPermissionsUi() {
        setPermRow(permAccessibility, "שירות נגישות (חובה לאכיפת הנעילה)", isAccessibilityEnabled())
        setPermRow(permDeviceAdmin, "מנהל מכשיר (מניעת הסרה)", isDeviceAdminEnabled())
        setPermRow(permOverlay, "תצוגה מעל אפליקציות (חזרה מהירה לנעילה)", Settings.canDrawOverlays(this))
        setPermRow(permDnd, "גישת 'נא לא להפריע' (השתקת התראות חוץ משיחות/צופר)", isDndGranted())
        setPermRow(permNotifListener, "גישה להתראות (ניקוי התראות חסומות)", isNotificationListenerEnabled())
        setPermRow(permWriteSettings, "שינוי הגדרות מערכת (שליטה בבהירות)", Settings.System.canWrite(this))
        setPermRow(permBattery, "החרגה מחיסכון סוללה (יציבות בסמסונג)", isIgnoringBatteryOptimizations())

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            permPostNotif.visibility = View.VISIBLE
            setPermRow(permPostNotif, "התראת טיימר ברקע (אנדרואיד 13+)", granted)
        } else {
            permPostNotif.visibility = View.GONE
        }
    }

    private fun setPermRow(tv: TextView, label: String, granted: Boolean) {
        if (granted) {
            tv.text = "✓  $label"
            tv.setTextColor(ContextCompat.getColor(this, R.color.status_ok))
        } else {
            tv.text = "✗  $label"
            tv.setTextColor(ContextCompat.getColor(this, R.color.status_missing))
        }
    }

    private fun isAccessibilityEnabled(): Boolean {
        val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        val enabled = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        return enabled.any {
            it.resolveInfo.serviceInfo.packageName == packageName &&
                it.resolveInfo.serviceInfo.name == LockAccessibilityService::class.java.name
        }
    }

    private fun isDeviceAdminEnabled(): Boolean {
        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        return dpm.isAdminActive(ComponentName(this, LockDeviceAdminReceiver::class.java))
    }

    private fun isDndGranted(): Boolean {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return nm.isNotificationPolicyAccessGranted
    }

    private fun isNotificationListenerEnabled(): Boolean {
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: return false
        return flat.split(':').any { entry ->
            ComponentName.unflattenFromString(entry)?.packageName == packageName
        }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }
}
