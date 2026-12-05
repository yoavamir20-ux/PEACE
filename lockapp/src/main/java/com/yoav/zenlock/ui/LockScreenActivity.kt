package com.yoav.zenlock.ui

import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.yoav.zenlock.R
import com.yoav.zenlock.data.LockManager
import com.yoav.zenlock.service.LockForegroundService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class LockScreenActivity : AppCompatActivity() {

    private lateinit var tvRemainingTimer: TextView
    private lateinit var tvUnlockTime: TextView
    private lateinit var rvAllowedApps: RecyclerView
    private lateinit var btnTorch: TextView

    private val handler = Handler(Looper.getMainLooper())
    private val unlockTimeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private var torchEnabled = false
    private var rearCameraId: String? = null
    private var cameraManager: CameraManager? = null
    private var activeDialog: AlertDialog? = null
    private var lastUnlockLabelMinute = -1L

    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            if (cameraId == rearCameraId) {
                torchEnabled = enabled
                runOnUiThread { updateTorchButtonUi() }
            }
        }

        override fun onTorchModeUnavailable(cameraId: String) {
            if (cameraId == rearCameraId) {
                torchEnabled = false
                runOnUiThread { updateTorchButtonUi() }
            }
        }
    }

    private val timerTick = object : Runnable {
        override fun run() {
            val remaining = LockManager.updateAndGetRemainingMs(this@LockScreenActivity)
            if (remaining <= 0L) {
                finishLockAndReturn()
                return
            }
            tvRemainingTimer.text = LockManager.formatDuration(remaining)

            // Round to nearest minute to avoid HH:mm flickering at second boundaries
            val unlockEpochMs = System.currentTimeMillis() + remaining
            val roundedMinute = (unlockEpochMs + 30_000L) / 60_000L
            if (roundedMinute != lastUnlockLabelMinute) {
                lastUnlockLabelMinute = roundedMinute
                val unlockStr = unlockTimeFormat.format(Date(roundedMinute * 60_000L))
                tvUnlockTime.text = "שחרור משוער: $unlockStr"
            }

            val remMod = remaining % 1000L
            val nextDelay = (if (remMod == 0L) 1000L else remMod) + 15L
            handler.postDelayed(this, nextDelay)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!LockManager.isLocked(this)) {
            finishLockAndReturn()
            return
        }

        setContentView(R.layout.activity_lock_screen)
        InsetsUtil.applySystemBarPadding(this, findViewById(R.id.rootLockScreen))

        tvRemainingTimer = findViewById(R.id.tvRemainingTimer)
        tvUnlockTime = findViewById(R.id.tvUnlockTime)
        rvAllowedApps = findViewById(R.id.rvAllowedApps)
        btnTorch = findViewById(R.id.btnTorch)

        // Disable back button while locked
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Intentionally blocked
            }
        })

        cameraManager = getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        findRearCameraWithFlash()
        setupAllowedAppsList()
        setupBottomControls()
    }

    override fun onStart() {
        super.onStart()
        try {
            cameraManager?.registerTorchCallback(torchCallback, handler)
        } catch (_: Exception) {
        }
    }

    override fun onStop() {
        try {
            cameraManager?.unregisterTorchCallback(torchCallback)
        } catch (_: Exception) {
        }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        LockManager.allowedConnectivityMode = null
        if (!LockManager.isLocked(this)) {
            finishLockAndReturn()
            return
        }
        LockForegroundService.ensureStarted(this)
        lastUnlockLabelMinute = -1L
        handler.removeCallbacks(timerTick)
        handler.post(timerTick)
    }

    override fun onPause() {
        handler.removeCallbacks(timerTick)
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacks(timerTick)
        activeDialog?.dismiss()
        activeDialog = null
        super.onDestroy()
    }

    private fun finishLockAndReturn() {
        handler.removeCallbacks(timerTick)
        activeDialog?.dismiss()
        activeDialog = null
        startActivity(Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        })
        finish()
    }

    private fun setupAllowedAppsList() {
        val pm = packageManager
        val whitelisted = LockManager.getWhitelist(this)
        val entries = mutableListOf<AppMenuEntry>()

        for (pkg in whitelisted) {
            if (pkg == packageName) continue
            val launchIntent = pm.getLaunchIntentForPackage(pkg) ?: continue
            val label = try {
                val appInfo = pm.getApplicationInfo(pkg, 0)
                pm.getApplicationLabel(appInfo).toString()
            } catch (_: Exception) {
                pkg
            }
            entries.add(AppMenuEntry(label = label, packageName = pkg, launchIntent = launchIntent))
        }

        entries.sortWith(
            compareBy<AppMenuEntry> { it.label.lowercase(Locale.getDefault()) }
                .thenBy { it.packageName }
        )

        rvAllowedApps.layoutManager = LinearLayoutManager(this)
        rvAllowedApps.adapter = LockAppsAdapter(entries) { entry ->
            try {
                startActivity(
                    Intent(entry.launchIntent).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                    }
                )
            } catch (_: Exception) {
                Toast.makeText(this, "לא ניתן לפתוח את ${entry.label}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun setupBottomControls() {
        btnTorch.setOnClickListener { toggleTorch() }
        findViewById<TextView>(R.id.btnBrightness).setOnClickListener { showBrightnessDialog() }
        findViewById<TextView>(R.id.btnVolume).setOnClickListener { showVolumeDialog() }

        findViewById<TextView>(R.id.btnWifi).setOnClickListener {
            LockManager.allowedConnectivityMode = "wifi"
            try {
                startActivity(Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {
                LockManager.allowedConnectivityMode = null
                Toast.makeText(this, "לא ניתן לפתוח הגדרות Wi-Fi", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<TextView>(R.id.btnBluetooth).setOnClickListener {
            LockManager.allowedConnectivityMode = "bluetooth"
            try {
                startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {
                LockManager.allowedConnectivityMode = null
                Toast.makeText(this, "לא ניתן לפתוח הגדרות Bluetooth", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun findRearCameraWithFlash() {
        try {
            val cm = cameraManager ?: return
            for (id in cm.cameraIdList) {
                val chars = cm.getCameraCharacteristics(id)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                if (hasFlash && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    rearCameraId = id
                    break
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun updateTorchButtonUi() {
        btnTorch.text = if (torchEnabled) "פנס: דולק" else "פנס"
        btnTorch.setTextColor(if (torchEnabled) 0xFFD0D0D0.toInt() else 0xFF787878.toInt())
    }

    private fun toggleTorch() {
        val camId = rearCameraId
        val cm = cameraManager
        if (camId == null || cm == null) {
            Toast.makeText(this, "הפנס אינו זמין", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val nextState = !torchEnabled
            cm.setTorchMode(camId, nextState)
            torchEnabled = nextState
            updateTorchButtonUi()
        } catch (_: Exception) {
            Toast.makeText(this, "הפנס תפוס כרגע (למשל ע״י המצלמה)", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showBrightnessDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 28, 48, 20)
        }

        val canWrite = Settings.System.canWrite(this)
        val isAutoMode = try {
            Settings.System.getInt(
                contentResolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            ) == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
        } catch (_: Exception) {
            false
        }

        val currentBrightness = try {
            Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
        } catch (_: Exception) {
            128
        }

        val tvPercent = TextView(this).apply {
            val pct = ((currentBrightness.coerceIn(5, 255) * 100) / 255)
            text = if (isAutoMode) "מצב: אוטומטי" else "עוצמה: $pct%"
            setTextColor(0xFFA0A0A0.toInt())
            setPadding(0, 0, 0, 10)
        }

        var updatingSwitchProgrammatically = false
        val autoSwitch = MaterialSwitch(this).apply {
            text = "בהירות אוטומטית"
            isChecked = isAutoMode
            isEnabled = canWrite
            setPadding(0, 0, 0, 14)
            setOnCheckedChangeListener { _, checked ->
                if (updatingSwitchProgrammatically) return@setOnCheckedChangeListener
                if (Settings.System.canWrite(this@LockScreenActivity)) {
                    try {
                        Settings.System.putInt(
                            contentResolver,
                            Settings.System.SCREEN_BRIGHTNESS_MODE,
                            if (checked) {
                                Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
                            } else {
                                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                            }
                        )
                        val lp = window.attributes
                        lp.screenBrightness = -1f
                        window.attributes = lp
                        val latest = try {
                            Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, currentBrightness)
                        } catch (_: Exception) {
                            currentBrightness
                        }
                        tvPercent.text = if (checked) "מצב: אוטומטי" else "עוצמה: ${(latest.coerceIn(5, 255) * 100) / 255}%"
                    } catch (_: Exception) {
                    }
                }
            }
        }

        val seekBar = SeekBar(this).apply {
            max = 255
            progress = currentBrightness.coerceIn(5, 255)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val value = progress.coerceIn(5, 255)
                    tvPercent.text = "עוצמה: ${(value * 100) / 255}%"
                    if (Settings.System.canWrite(this@LockScreenActivity)) {
                        try {
                            if (autoSwitch.isChecked) {
                                updatingSwitchProgrammatically = true
                                autoSwitch.isChecked = false
                                updatingSwitchProgrammatically = false
                            }
                            Settings.System.putInt(
                                contentResolver,
                                Settings.System.SCREEN_BRIGHTNESS_MODE,
                                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                            )
                            Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, value)
                            val lp = window.attributes
                            lp.screenBrightness = -1f
                            window.attributes = lp
                        } catch (_: Exception) {
                        }
                    } else {
                        val lp = window.attributes
                        lp.screenBrightness = value / 255f
                        window.attributes = lp
                    }
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        container.addView(autoSwitch)
        container.addView(tvPercent)
        container.addView(seekBar)
        if (!canWrite) {
            val hint = TextView(this).apply {
                text = "לשליטה מערכתית בבהירות, אשר ב-Peace את הרשאת 'שינוי הגדרות מערכת'."
                setTextColor(0xFF787878.toInt())
                textSize = 12f
                setPadding(0, 16, 0, 0)
            }
            container.addView(hint)
        }

        activeDialog?.dismiss()
        activeDialog = MaterialAlertDialogBuilder(this)
            .setTitle("בהירות מסך")
            .setView(container)
            .setPositiveButton("סגור", null)
            .show()
    }

    private fun showVolumeDialog() {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 28, 48, 20)
        }
        var dndToastShown = false

        fun addStreamSlider(title: String, streamType: Int) {
            val tv = TextView(this).apply {
                text = title
                setTextColor(0xFFA0A0A0.toInt())
                setPadding(0, 16, 0, 8)
            }
            val maxVol = am.getStreamMaxVolume(streamType)
            val curVol = am.getStreamVolume(streamType)
            val sb = SeekBar(this).apply {
                max = maxVol
                progress = curVol
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        if (fromUser) {
                            try {
                                am.setStreamVolume(streamType, progress, 0)
                            } catch (_: SecurityException) {
                                if (!dndToastShown) {
                                    dndToastShown = true
                                    Toast.makeText(
                                        this@LockScreenActivity,
                                        "אין הרשאת 'נא לא להפריע' לשינוי עוצמת הצלצול",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }
                        }
                    }

                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                })
            }
            container.addView(tv)
            container.addView(sb)
        }

        addStreamSlider("מדיה (Spotify / רעש לבן)", AudioManager.STREAM_MUSIC)
        addStreamSlider("צלצול שיחות", AudioManager.STREAM_RING)
        addStreamSlider("שיחה (אפרכסת / רמקול)", AudioManager.STREAM_VOICE_CALL)

        activeDialog?.dismiss()
        activeDialog = MaterialAlertDialogBuilder(this)
            .setTitle("עוצמת שמע")
            .setView(container)
            .setPositiveButton("סגור", null)
            .show()
    }

    private data class AppMenuEntry(
        val label: String,
        val packageName: String,
        val launchIntent: Intent
    )

    private class LockAppsAdapter(
        private val items: List<AppMenuEntry>,
        private val onClick: (AppMenuEntry) -> Unit
    ) : RecyclerView.Adapter<LockAppsAdapter.VH>() {

        class VH(val tv: TextView) : RecyclerView.ViewHolder(tv)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_lock_app, parent, false) as TextView
            return VH(view)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.tv.text = item.label
            holder.tv.setOnClickListener { onClick(item) }
        }

        override fun getItemCount(): Int = items.size
    }
}
