package com.yoav.zenlock.service

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.InputMethodManager
import com.yoav.zenlock.data.LockManager
import com.yoav.zenlock.ui.LockScreenActivity
import java.lang.ref.WeakReference
import java.util.Locale

class LockAccessibilityService : AccessibilityService() {

    private var powerManager: PowerManager? = null
    private var keyguardManager: KeyguardManager? = null
    private var inputMethodManager: InputMethodManager? = null
    private var windowManager: WindowManager? = null

    private var lastRedirectMs = 0L
    private var lastRedirectPkg: String? = null
    private var lastShadeDismissMs = 0L
    private var lastWindowScanMs = 0L
    private var lastKeyboardCacheMs = 0L
    private var cachedKeyboardPackages: Set<String> = emptySet()

    private var consecutiveShadeTicks = 0
    @Volatile
    private var watchdogRunning = false
    private var screenReceiverRegistered = false

    private val watchdogHandler = Handler(Looper.getMainLooper())

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    // Zero background wakeups while screen is off
                    stopWatchdog()
                }
                Intent.ACTION_SCREEN_ON,
                Intent.ACTION_USER_PRESENT -> {
                    if (LockManager.isLocked(this@LockAccessibilityService)) {
                        val km = getKeyguard()
                        if (!km.isKeyguardLocked) {
                            ensureWatchdogRunning()
                            if (isNotificationShadeExpanded()) {
                                dismissNotificationShade(forceBack = false)
                            } else if (hasBlockedApplicationWindow()) {
                                LockManager.allowedConnectivityMode = null
                                redirectToLockScreen("wake_blocked")
                            }
                        }
                    } else {
                        stopWatchdog()
                    }
                }
            }
        }
    }

    private val watchdogRunnable = object : Runnable {
        override fun run() {
            if (!LockManager.isLocked(this@LockAccessibilityService)) {
                stopWatchdog()
                return
            }

            val pm = getPower()
            val km = getKeyguard()

            // Stop spinning completely while screen is off or keyguard is up;
            // screenStateReceiver (ACTION_USER_PRESENT / ACTION_SCREEN_ON) or next event will resume.
            if (!pm.isInteractive || km.isKeyguardLocked) {
                stopWatchdog()
                return
            }

            if (isNotificationShadeExpanded()) {
                consecutiveShadeTicks++
                dismissNotificationShade(forceBack = consecutiveShadeTicks >= 2)
                if (consecutiveShadeTicks >= 4) {
                    redirectToLockScreen("stubborn_shade")
                }
                watchdogHandler.postDelayed(this, 120L)
                return
            }

            consecutiveShadeTicks = 0
            if (hasBlockedApplicationWindow()) {
                LockManager.allowedConnectivityMode = null
                redirectToLockScreen("watchdog_blocked")
            }

            watchdogHandler.postDelayed(this, 350L)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instanceRef = WeakReference(this)
        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        inputMethodManager = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        refreshKeyboardCache(force = true)
        registerScreenStateReceiver()

        if (LockManager.isLocked(this)) {
            LockManager.applyLockDnd(this)
            try {
                LockForegroundService.start(this)
            } catch (_: Exception) {
            }
            if (getPower().isInteractive && !getKeyguard().isKeyguardLocked) {
                ensureWatchdogRunning()
            }
            redirectToLockScreen("service_connected")
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        cleanupService()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        cleanupService()
        super.onDestroy()
    }

    private fun cleanupService() {
        if (instanceRef?.get() === this) instanceRef = null
        stopWatchdog()
        if (screenReceiverRegistered) {
            try {
                unregisterReceiver(screenStateReceiver)
            } catch (_: Exception) {
            }
            screenReceiverRegistered = false
        }
    }

    private fun registerScreenStateReceiver() {
        if (screenReceiverRegistered) return
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenStateReceiver, filter)
            }
            screenReceiverRegistered = true
        } catch (_: Exception) {
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (!LockManager.isLocked(this)) {
            stopWatchdog()
            return
        }

        // Do not interfere while the system screen lock (PIN/fingerprint) is active
        if (getKeyguard().isKeyguardLocked) {
            stopWatchdog()
            return
        }

        ensureWatchdogRunning()

        // TYPE_WINDOWS_CHANGED often has a null packageName; handle it first for instant shade & split-screen enforcement
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            if (isNotificationShadeExpanded()) {
                dismissNotificationShade(forceBack = false)
            } else if (hasBlockedApplicationWindow()) {
                LockManager.allowedConnectivityMode = null
                redirectToLockScreen("windows_changed")
            }
            return
        }

        val pkg = event.packageName?.toString() ?: return
        val cls = event.className?.toString() ?: ""

        // Always allow keyboards so user can type in SMS, Notes, Maps, Contacts
        if (isKeyboardPackage(pkg)) return

        // Allow runtime permission grant dialogs (e.g., Camera/Maps asking for location), block permission settings
        if (pkg == "com.google.android.permissioncontroller" || pkg == "com.android.permissioncontroller") {
            val lowerCls = cls.lowercase(Locale.ROOT)
            if (lowerCls.contains("grantpermissions")) {
                return
            }
            redirectToLockScreen(pkg)
            return
        }

        // Handle SystemUI carefully: allow volume slider, biometric prompt, incoming call heads-up, power menu;
        // block notification shade, quick settings, and recents.
        if (pkg == "com.android.systemui") {
            val isRecents = isRecentsScreen(cls)
            if (isRecents) {
                dismissNotificationShade(forceBack = true)
                redirectToLockScreen("recents")
                return
            }
            if (isNotificationShadeExpanded() || isExplicitShadeEvent(event, cls)) {
                dismissNotificationShade(forceBack = false)
            }
            return
        }

        // Handle Samsung Edge Panel: ignore thin idle handle, block when panel is actually expanded
        if (pkg == SAMSUNG_EDGE_PANEL_PKG) {
            if (isEdgePanelExpanded()) {
                LockManager.allowedConnectivityMode = null
                performGlobalAction(GLOBAL_ACTION_BACK)
                redirectToLockScreen(pkg)
            }
            return
        }

        // Detect split-screen / pop-up view bypasses; full check on window state changes, throttled on content changes
        val now = SystemClock.elapsedRealtime()
        val shouldScanWindows = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            (now - lastWindowScanMs >= 300L)
        if (shouldScanWindows) {
            lastWindowScanMs = now
            if (hasBlockedApplicationWindow()) {
                LockManager.allowedConnectivityMode = null
                redirectToLockScreen("multiwindow_$pkg")
                return
            }
        }

        // Handle Settings strictly: ONLY allow actual Wi-Fi or Bluetooth screens launched from LockScreenActivity
        if (pkg == "com.android.settings" || pkg == "com.samsung.android.settings") {
            if (isSafeConnectivitySettingsScreen(event, cls)) {
                return
            } else {
                LockManager.allowedConnectivityMode = null
                redirectToLockScreen(pkg)
                return
            }
        }

        // Allow Google Pay NFC / tap-to-pay overlays inside GMS without opening Play Services settings
        if (pkg == "com.google.android.gms") {
            val lowerCls = cls.lowercase(Locale.ROOT)
            if (lowerCls.contains("wallet") || lowerCls.contains("tapandpay") || lowerCls.contains("pay")) {
                return
            }
            redirectToLockScreen(pkg)
            return
        }

        // Allowed package (Peace, Calls, Contacts, SMS, Tzofar, Camera, Spotify, Notes, Payments, Transit)
        if (LockManager.isPackageAllowed(this, pkg)) {
            if (pkg != packageName && event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                LockManager.allowedConnectivityMode = null
            }
            return
        }

        // Any other app (Home Launcher, Package Installer, Play Store, Browser, Social Media) -> Block!
        LockManager.allowedConnectivityMode = null
        redirectToLockScreen(pkg)
    }

    override fun onInterrupt() {
        // Required override
    }

    private fun getPower(): PowerManager {
        return powerManager ?: (getSystemService(Context.POWER_SERVICE) as PowerManager).also { powerManager = it }
    }

    private fun getKeyguard(): KeyguardManager {
        return keyguardManager ?: (getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).also { keyguardManager = it }
    }

    private fun getScreenDimensions(): Pair<Int, Int> {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val wm = windowManager ?: (getSystemService(Context.WINDOW_SERVICE) as WindowManager).also { windowManager = it }
                val bounds = wm.currentWindowMetrics.bounds
                Pair(bounds.width(), bounds.height())
            } else {
                val dm = resources.displayMetrics
                Pair(dm.widthPixels, dm.heightPixels)
            }
        } catch (_: Exception) {
            val dm = resources.displayMetrics
            Pair(dm.widthPixels, dm.heightPixels)
        }
    }

    private fun ensureWatchdogRunning() {
        if (!watchdogRunning) {
            watchdogRunning = true
            watchdogHandler.removeCallbacks(watchdogRunnable)
            watchdogHandler.postDelayed(watchdogRunnable, 200L)
        }
    }

    private fun stopWatchdog() {
        watchdogRunning = false
        consecutiveShadeTicks = 0
        watchdogHandler.removeCallbacks(watchdogRunnable)
    }

    private fun dismissNotificationShade(forceBack: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!forceBack && now - lastShadeDismissMs < 100L) return
        lastShadeDismissMs = now

        if (forceBack) {
            performGlobalAction(GLOBAL_ACTION_BACK)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
        } else if (!forceBack) {
            performGlobalAction(GLOBAL_ACTION_BACK)
        }
    }

    private fun isEdgePanelExpanded(): Boolean {
        return try {
            val activeWindows = windows ?: return false
            val (screenWidth, _) = getScreenDimensions()
            val minWidth = (screenWidth * 0.15f).toInt()
            val rect = Rect()
            for (win in activeWindows) {
                val winPkg = win.root?.packageName?.toString() ?: continue
                if (winPkg == SAMSUNG_EDGE_PANEL_PKG) {
                    win.getBoundsInScreen(rect)
                    if (rect.width() >= minWidth) return true
                }
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun isNotificationShadeExpanded(): Boolean {
        return try {
            val activeWindows = windows ?: return false
            val (screenWidth, screenHeight) = getScreenDimensions()
            val minWidthFraction = if (screenWidth > screenHeight) 0.38f else 0.65f
            val rect = Rect()

            for (win in activeWindows) {
                if (win.type != AccessibilityWindowInfo.TYPE_SYSTEM &&
                    win.type != AccessibilityWindowInfo.TYPE_APPLICATION
                ) {
                    continue
                }

                val root = win.root
                val winPkg = root?.packageName?.toString() ?: ""
                val winTitle = win.title?.toString()?.lowercase(Locale.ROOT) ?: ""

                val isSystemUi = winPkg == "com.android.systemui"
                val hasShadeTitle = hasShadeTitleHint(winTitle)

                if (!isSystemUi && !hasShadeTitle) continue

                win.getBoundsInScreen(rect)
                val isShadeGeometry = rect.top <= (screenHeight * 0.06f).toInt() &&
                    rect.height() >= (screenHeight * 0.18f).toInt() &&
                    rect.width() >= (screenWidth * minWidthFraction).toInt()

                if (!isShadeGeometry && !hasShadeTitle) continue

                val infoBlob = buildString {
                    append(winTitle).append(' ')
                    if (root != null) {
                        collectNodeTextAndIds(root, this, intArrayOf(0), 50)
                    }
                }.lowercase(Locale.ROOT)

                // 1. Definite Quick Panel / Notification Shade (never bypassed by One UI's built-in volume slider or power icon)
                if (hasShadeTitle || isDefiniteShadeContent(infoBlob)) {
                    return true
                }

                // 2. Allow genuine standalone SystemUI overlays (volume slider, power menu, biometrics, incoming call/Tzofar heads-up)
                if (isStandaloneAllowedOverlay(infoBlob, rect, screenWidth, screenHeight)) {
                    continue
                }

                return true
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun hasShadeTitleHint(text: String): Boolean {
        return text.contains("notification shade") ||
            text.contains("quick settings") ||
            text.contains("quick panel") ||
            text.contains("notification panel") ||
            text.contains("וילון ההתראות") ||
            text.contains("הגדרות מהירות") ||
            text.contains("חלונית ההתראות")
    }

    private fun isDefiniteShadeContent(blob: String): Boolean {
        val shadeMarkers = listOf(
            "qs_panel", "qs_container", "qs_tile", "quick_settings", "sec_qs",
            "notification_stack", "notification_panel", "brightness_slider", "sec_brightness",
            "no notifications", "אין התראות",
            "notification settings", "הגדרות התראות",
            "clear all", "נקה הכל",
            "edit buttons", "media output", "device control", "פלט מדיה", "בקרת מכשיר"
        )
        return shadeMarkers.any { blob.contains(it) }
    }

    private fun isStandaloneAllowedOverlay(
        blob: String,
        rect: Rect,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        // Biometrics, lock screen bouncer, screenshot UI
        val alwaysStandalone = listOf(
            "biometric", "fingerprint", "טביעת אצבע",
            "keyguard", "bouncer",
            "screenshot", "צילום מסך"
        )
        if (alwaysStandalone.any { blob.contains(it) }) return true

        // Power menu (GlobalActions)
        val isPowerMenu = blob.contains("globalactions") ||
            blob.contains("global_actions") ||
            ((blob.contains("power off") || blob.contains("כיבוי")) &&
                (blob.contains("restart") || blob.contains("הפעלה מחדש")))
        if (isPowerMenu) return true

        // Standalone volume dialog (never covers full screen height & top edge simultaneously)
        val isVolumeDialog = (blob.contains("volume_dialog") || blob.contains("sec_volume") ||
            blob.contains("volume") || blob.contains("עוצמת קול")) &&
            (rect.height() < (screenHeight * 0.70f).toInt() || rect.width() < (screenWidth * 0.45f).toInt())
        if (isVolumeDialog) return true

        // Short heads-up banner for incoming calls or Tzofar/Red Alert
        val isShortBanner = rect.height() < (screenHeight * 0.30f).toInt()
        if (isShortBanner) {
            val bannerTokens = listOf(
                "incall", "incoming call", "שיחה נכנסת", "answer", "decline", "ענה", "דחה",
                "tzofar", "צופר", "צבע אדום", "red alert"
            )
            if (bannerTokens.any { blob.contains(it) }) return true
        }

        return false
    }


    private fun hasBlockedApplicationWindow(): Boolean {
        return try {
            val activeWindows = windows ?: return false
            val (screenWidth, _) = getScreenDimensions()
            val minEdgeWidth = (screenWidth * 0.15f).toInt()
            val rect = Rect()

            for (win in activeWindows) {
                val root = win.root ?: continue
                val winPkg = root.packageName?.toString() ?: continue

                if (winPkg == SAMSUNG_EDGE_PANEL_PKG) {
                    win.getBoundsInScreen(rect)
                    if (rect.width() >= minEdgeWidth) return true
                    continue
                }

                if (win.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue

                if (winPkg == "com.android.settings" || winPkg == "com.samsung.android.settings") {
                    if (LockManager.allowedConnectivityMode == null) return true
                    continue
                }
                if (winPkg == "com.google.android.gms") continue
                if (winPkg == "com.google.android.permissioncontroller" || winPkg == "com.android.permissioncontroller") continue
                if (isKeyboardPackage(winPkg)) continue
                if (!LockManager.isPackageAllowed(this, winPkg)) {
                    return true
                }
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun refreshKeyboardCache(force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastKeyboardCacheMs < 30_000L) return
        lastKeyboardCacheMs = now
        try {
            val imm = inputMethodManager
                ?: (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).also { inputMethodManager = it }
            cachedKeyboardPackages = imm.enabledInputMethodList.map { it.packageName }.toSet()
        } catch (_: Exception) {
        }
    }

    private fun isKeyboardPackage(pkg: String): Boolean {
        refreshKeyboardCache(force = false)
        return pkg in cachedKeyboardPackages
    }

    private fun isRecentsScreen(cls: String): Boolean {
        val lowerCls = cls.lowercase(Locale.ROOT)
        return lowerCls.contains("recents") || lowerCls.contains("overview")
    }

    private fun isExplicitShadeEvent(event: AccessibilityEvent, cls: String): Boolean {
        val lowerCls = cls.lowercase(Locale.ROOT)
        val combinedText = event.text?.joinToString(" ")?.lowercase(Locale.ROOT) ?: ""

        // Explicit shade / quick-panel classes or titles always win (even if One UI Quick Panel contains volume/power widgets)
        if (lowerCls.contains("shade") || lowerCls.contains("quicksettings") || lowerCls.contains("qspanel")) {
            return true
        }
        if (hasShadeTitleHint(combinedText) || isDefiniteShadeContent(combinedText)) {
            return true
        }

        return false
    }

    private fun isSafeConnectivitySettingsScreen(event: AccessibilityEvent, cls: String): Boolean {
        val mode = LockManager.allowedConnectivityMode ?: return false
        val lowerCls = cls.lowercase(Locale.ROOT)

        // 1. Hard-block dangerous Settings classes immediately (including Settings Search)
        val forbiddenClassKeywords = listOf(
            "deviceadmin", "accessibility", "installedapp", "manageapp",
            "application", "datetime", "dateandtime", "homepage",
            "notificationaccess", "notificationlistener", "development",
            "reset", "factory", "uninstall", "security", "biometric",
            "zenmode", "connections", "search"
        )
        if (forbiddenClassKeywords.any { lowerCls.contains(it) }) return false

        // 2. Recursively gather visible text from the active Settings window (bounded to 60 nodes for speed)
        val collected = StringBuilder()
        event.text?.forEach { collected.append(it).append(' ') }
        rootInActiveWindow?.let { root ->
            collectNodeText(root, collected, intArrayOf(0), 60)
        }
        val textBlob = collected.toString().lowercase(Locale.ROOT)

        // 3. Block immediately if ANY dangerous or parent Settings menu text appears anywhere on screen
        val forbiddenTexts = listOf(
            "device admin", "מנהל מכשיר", "מנהלי מכשיר",
            "accessibility", "נגישות",
            "com.yoav.zenlock", "app info", "פרטי יישום", "פרטי אפליקציה",
            "תאריך ושעה", "date and time",
            "uninstall", "הסר התקנה", "הסרת התקנה",
            "אלץ עצירה", "force stop",
            "יישומים", "אפליקציות", "ניהול כללי", "general management",
            "אבטחה ופרטיות", "security and privacy", "auto blocker",
            "developer options", "אפשרויות מפתח", "special access", "גישה מיוחדת",
            "connected devices", "התקנים מחוברים", "accounts and backup", "חשבונות וגיבוי",
            "airplane mode", "מצב טיסה", "mobile networks", "רשתות תקשורת",
            "sim manager", "מנהל sim", "data usage", "שימוש בנתונים",
            "nfc and contactless", "mobile hotspot", "נתב אלחוטי",
            "search settings", "חיפוש בהגדרות", "recent searches", "חיפושים אחרונים",
            "about phone", "software information",
            "modes and routines", "do not disturb", "device care", "digital wellbeing",
            "sound and vibration", "lock screen", "default apps"
        )
        if (forbiddenTexts.any { textBlob.contains(it) }) return false

        // 4. Strict positive match: screen MUST actually belong to the requested Wi-Fi or Bluetooth flow
        val requiredTextHints = if (mode == "wifi") {
            listOf("wi-fi", "wifi", "אינטרנט", "רשת", "סיסמה", "password", "התחבר", "connect")
        } else {
            listOf("bluetooth", "בלוטות", "בלוטוס", "שיוך", "התאמה", "pair", "התקנים", "devices", "סריקה", "scan")
        }

        if (requiredTextHints.any { textBlob.contains(it) }) return true

        // Allow only the initial transition class while the Wi-Fi/BT Activity is still inflating
        val strictClassHints = if (mode == "wifi") {
            listOf("wifi", "network", "internet")
        } else {
            listOf("bluetooth")
        }
        return strictClassHints.any { lowerCls.contains(it) }
    }

    private fun collectNodeText(
        node: AccessibilityNodeInfo?,
        out: StringBuilder,
        visitedCount: IntArray,
        maxNodes: Int
    ) {
        if (node == null || visitedCount[0] >= maxNodes) return
        visitedCount[0]++

        node.text?.let {
            if (it.isNotEmpty()) out.append(it).append(' ')
        }
        node.contentDescription?.let {
            if (it.isNotEmpty()) out.append(it).append(' ')
        }

        val count = node.childCount
        for (i in 0 until count) {
            if (visitedCount[0] >= maxNodes) break
            collectNodeText(node.getChild(i), out, visitedCount, maxNodes)
        }
    }

    private fun collectNodeTextAndIds(
        node: AccessibilityNodeInfo?,
        out: StringBuilder,
        visitedCount: IntArray,
        maxNodes: Int
    ) {
        if (node == null || visitedCount[0] >= maxNodes) return
        visitedCount[0]++

        node.viewIdResourceName?.let {
            if (it.isNotEmpty()) out.append(it).append(' ')
        }
        node.text?.let {
            if (it.isNotEmpty()) out.append(it).append(' ')
        }
        node.contentDescription?.let {
            if (it.isNotEmpty()) out.append(it).append(' ')
        }

        val count = node.childCount
        for (i in 0 until count) {
            if (visitedCount[0] >= maxNodes) break
            collectNodeTextAndIds(node.getChild(i), out, visitedCount, maxNodes)
        }
    }

    private fun redirectToLockScreen(sourceTag: String) {
        val now = SystemClock.elapsedRealtime()
        if (sourceTag == lastRedirectPkg && now - lastRedirectMs < 100L) return
        lastRedirectMs = now
        lastRedirectPkg = sourceTag

        val intent = Intent(this, LockScreenActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
        }
        try {
            startActivity(intent)
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val SAMSUNG_EDGE_PANEL_PKG = "com.samsung.android.app.cocktailbarservice"

        @Volatile
        private var instanceRef: WeakReference<LockAccessibilityService>? = null

        fun onLockStarted() {
            instanceRef?.get()?.let { service ->
                service.watchdogHandler.post { service.ensureWatchdogRunning() }
            }
        }

        fun onLockEnded() {
            instanceRef?.get()?.let { service ->
                service.watchdogHandler.post { service.stopWatchdog() }
            }
        }
    }
}
