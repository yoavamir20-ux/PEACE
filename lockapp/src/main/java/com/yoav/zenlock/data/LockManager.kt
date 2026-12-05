package com.yoav.zenlock.data

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import com.yoav.zenlock.receiver.LockExpiryReceiver
import com.yoav.zenlock.service.LockAccessibilityService
import com.yoav.zenlock.service.LockForegroundService
import com.yoav.zenlock.service.LockNotificationListener
import java.util.Locale

object LockManager {
    private const val PREFS_NAME = "zenlock_secure_prefs"
    private const val KEY_LOCK_ACTIVE = "lock_active"
    private const val KEY_REMAINING_MS = "remaining_ms"
    private const val KEY_LAST_ELAPSED_MS = "last_elapsed_ms"
    private const val KEY_LAST_WALL_MS = "last_wall_ms"
    private const val KEY_LAST_BOOT_COUNT = "last_boot_count"
    private const val KEY_LAST_DURATION_MS = "last_duration_ms"
    private const val KEY_WHITELIST = "whitelist_packages"
    private const val KEY_WHITELIST_INITIALIZED = "whitelist_initialized"
    private const val KEY_NOTES_AUTO_ADDED = "notes_auto_added"
    private const val KEY_PREV_DND_SAVED = "prev_dnd_saved"
    private const val KEY_PREV_DND_FILTER = "prev_dnd_filter"
    private const val KEY_PREV_POLICY_CATS = "prev_policy_cats"
    private const val KEY_PREV_POLICY_CALLS = "prev_policy_calls"
    private const val KEY_PREV_POLICY_MSGS = "prev_policy_msgs"
    private const val KEY_PREV_POLICY_VISUAL = "prev_policy_visual"
    private const val KEY_PREV_POLICY_CONVERSATIONS = "prev_policy_conversations"
    private const val KEY_NOTIF_PERM_REQUESTED = "notif_perm_requested"

    const val NOTES_PACKAGE_NAME = "com.yoav.zennotes"

    // Hard safety net: 0 seconds to strictly 24 hours maximum
    const val MAX_LOCK_DURATION_MS: Long = 24L * 60L * 60L * 1000L
    private const val DEFAULT_TIMER_DURATION_MS: Long = 60L * 60L * 1000L

    // Transient in-memory flag allowing Wi-Fi / Bluetooth connectivity settings when launched from LockScreenActivity
    @Volatile
    var allowedConnectivityMode: String? = null // "wifi", "bluetooth", or null

    // In-memory state cache to avoid disk I/O & Binder IPC on hot paths (AccessibilityService)
    @Volatile
    private var memInitialized = false
    @Volatile
    private var memLockActive = false
    @Volatile
    private var memEndElapsedMs = 0L
    @Volatile
    private var memBootCount = -1
    @Volatile
    private var cachedWhitelist: Set<String>? = null

    // Always-allowed core call / alert / payment-NFC / biometric packages
    val ALWAYS_ALLOWED_SYSTEM_PACKAGES = setOf(
        "com.yoav.zenlock",
        "com.samsung.android.incallui",
        "com.samsung.android.app.telephonyui",
        "com.android.incallui",
        "com.android.server.telecom",
        "com.android.phone",
        "com.android.emergency",
        "com.samsung.android.dialer",
        "com.android.dialer",
        "com.google.android.dialer",
        "com.android.nfc",
        "com.samsung.android.biometrics.app.setting",
        "com.samsung.android.authfw",
        "com.samsung.android.spayfw"
    )

    // Default suggested packages matching user's exact needs
    val DEFAULT_WHITELIST_PACKAGES = setOf(
        "com.samsung.android.dialer",
        "com.google.android.dialer",
        "com.android.dialer",
        "com.samsung.android.app.contacts",
        "com.google.android.contacts",
        "com.android.contacts",
        "com.google.android.apps.messaging",
        "com.samsung.android.messaging",
        "com.tzofar.redalert",
        "com.alert.redalert",
        "com.oref.alerts",
        "com.alert.meserhadash",
        "com.sec.android.app.camera",
        "com.spotify.music",
        "com.google.android.apps.maps",
        "il.co.egged.eggedapp",
        "il.co.hopon.client",
        "com.tranzmate",
        "com.google.android.apps.walletnfcrel",
        "com.bnhp.payments.app",
        "com.payboxapp",
        "com.paypal.android.p2pmobile",
        "com.pango.android",
        NOTES_PACKAGE_NAME
    )

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun currentBootCount(context: Context): Int {
        return try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        } catch (_: Exception) {
            -1
        }
    }

    @Synchronized
    private fun ensureLoaded(context: Context) {
        if (memInitialized) return
        val p = prefs(context)
        if (!p.getBoolean(KEY_LOCK_ACTIVE, false)) {
            memLockActive = false
            memEndElapsedMs = 0L
            memBootCount = currentBootCount(context)
            memInitialized = true
            return
        }

        val savedRemaining = p.getLong(KEY_REMAINING_MS, 0L).coerceIn(0L, MAX_LOCK_DURATION_MS)
        val lastElapsed = p.getLong(KEY_LAST_ELAPSED_MS, 0L)
        val lastWall = p.getLong(KEY_LAST_WALL_MS, 0L)
        val lastBoot = p.getInt(KEY_LAST_BOOT_COUNT, -1)

        val nowElapsed = SystemClock.elapsedRealtime()
        val nowWall = System.currentTimeMillis()
        val nowBoot = currentBootCount(context)

        val rebooted = (lastBoot != -1 && nowBoot != -1 && nowBoot != lastBoot) || (nowElapsed < lastElapsed)

        val delta: Long = if (!rebooted) {
            (nowElapsed - lastElapsed).coerceAtLeast(0L)
        } else {
            if (lastWall > 0L && nowWall > lastWall) {
                (nowWall - lastWall).coerceIn(0L, MAX_LOCK_DURATION_MS)
            } else {
                0L
            }
        }

        val remaining = (savedRemaining - delta).coerceIn(0L, MAX_LOCK_DURATION_MS)
        memBootCount = nowBoot
        memInitialized = true

        if (remaining <= 0L) {
            memLockActive = false
            memEndElapsedMs = 0L
            clearLock(context)
        } else {
            memLockActive = true
            memEndElapsedMs = nowElapsed + remaining
            if (rebooted) {
                // Commit reconciled post-reboot state immediately so a second reboot stays accurate
                p.edit()
                    .putLong(KEY_REMAINING_MS, remaining)
                    .putLong(KEY_LAST_ELAPSED_MS, nowElapsed)
                    .putLong(KEY_LAST_WALL_MS, nowWall)
                    .putInt(KEY_LAST_BOOT_COUNT, nowBoot)
                    .commit()
            }
        }
    }

    @Synchronized
    fun startLock(context: Context, durationMs: Long): Boolean {
        val clamped = durationMs.coerceIn(0L, MAX_LOCK_DURATION_MS)
        if (clamped <= 0L) return false

        ensureDefaultWhitelist(context)
        allowedConnectivityMode = null

        val nowElapsed = SystemClock.elapsedRealtime()
        val nowWall = System.currentTimeMillis()
        val bootCount = currentBootCount(context)

        memInitialized = true
        memLockActive = true
        memEndElapsedMs = nowElapsed + clamped
        memBootCount = bootCount

        // Use commit() so lock state survives immediate forced reboot
        prefs(context).edit()
            .putBoolean(KEY_LOCK_ACTIVE, true)
            .putLong(KEY_REMAINING_MS, clamped)
            .putLong(KEY_LAST_ELAPSED_MS, nowElapsed)
            .putLong(KEY_LAST_WALL_MS, nowWall)
            .putInt(KEY_LAST_BOOT_COUNT, bootCount)
            .putLong(KEY_LAST_DURATION_MS, clamped)
            .commit()

        applyLockDnd(context)
        LockNotificationListener.requestPurge()
        LockAccessibilityService.onLockStarted()
        scheduleExpiryAlarm(context, clamped)
        return true
    }

    /**
     * Fast, monotonic remaining time check (zero disk I/O and zero Binder IPC once loaded).
     * Immune to system clock tampering while powered on.
     * Returns remaining milliseconds (0 means lock has expired and been cleared).
     */
    @Synchronized
    fun updateAndGetRemainingMs(context: Context): Long {
        ensureLoaded(context)
        if (!memLockActive) return 0L

        val nowElapsed = SystemClock.elapsedRealtime()
        val remaining = (memEndElapsedMs - nowElapsed).coerceIn(0L, MAX_LOCK_DURATION_MS)
        if (remaining <= 0L) {
            clearLock(context)
            return 0L
        }
        return remaining
    }

    /**
     * Persists a checkpoint of remaining time and wall clock for accurate reboot recovery.
     * Called periodically (e.g. every 30s) and synchronously on ACTION_SHUTDOWN.
     */
    @Synchronized
    fun checkpoint(context: Context, sync: Boolean = false) {
        ensureLoaded(context)
        if (!memLockActive) return

        val nowElapsed = SystemClock.elapsedRealtime()
        val remaining = (memEndElapsedMs - nowElapsed).coerceIn(0L, MAX_LOCK_DURATION_MS)
        if (remaining <= 0L) {
            clearLock(context)
            return
        }

        val editor = prefs(context).edit()
            .putLong(KEY_REMAINING_MS, remaining)
            .putLong(KEY_LAST_ELAPSED_MS, nowElapsed)
            .putLong(KEY_LAST_WALL_MS, System.currentTimeMillis())
            .putInt(KEY_LAST_BOOT_COUNT, if (memBootCount != -1) memBootCount else currentBootCount(context))

        if (sync) editor.commit() else editor.apply()
    }

    @Synchronized
    fun isLocked(context: Context): Boolean {
        return updateAndGetRemainingMs(context) > 0L
    }

    @Synchronized
    private fun clearLock(context: Context) {
        allowedConnectivityMode = null
        memInitialized = true
        memLockActive = false
        memEndElapsedMs = 0L

        prefs(context).edit()
            .putBoolean(KEY_LOCK_ACTIVE, false)
            .putLong(KEY_REMAINING_MS, 0L)
            .commit()

        cancelExpiryAlarm(context)
        restorePreviousDnd(context)
        LockAccessibilityService.onLockEnded()
        LockForegroundService.stop(context)
    }

    fun getLastDurationMs(context: Context): Long {
        val saved = prefs(context).getLong(KEY_LAST_DURATION_MS, DEFAULT_TIMER_DURATION_MS)
        return saved.coerceIn(1000L, MAX_LOCK_DURATION_MS)
    }

    fun wasNotifPermissionRequested(context: Context): Boolean {
        return prefs(context).getBoolean(KEY_NOTIF_PERM_REQUESTED, false)
    }

    fun markNotifPermissionRequested(context: Context) {
        prefs(context).edit().putBoolean(KEY_NOTIF_PERM_REQUESTED, true).apply()
    }

    fun scheduleExpiryAlarm(context: Context, remainingMs: Long) {
        try {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = expiryPendingIntent(context)
            val triggerAt = SystemClock.elapsedRealtime() + remainingMs.coerceAtLeast(1000L) + 250L
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
        } catch (_: Exception) {
        }
    }

    private fun cancelExpiryAlarm(context: Context) {
        try {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.cancel(expiryPendingIntent(context))
        } catch (_: Exception) {
        }
    }

    private fun expiryPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context.applicationContext, LockExpiryReceiver::class.java)
        return PendingIntent.getBroadcast(
            context.applicationContext,
            2002,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun applyLockDnd(context: Context) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (!nm.isNotificationPolicyAccessGranted) return

            val p = prefs(context)
            if (!p.getBoolean(KEY_PREV_DND_SAVED, false)) {
                val curPolicy = nm.notificationPolicy
                val editor = p.edit()
                    .putInt(KEY_PREV_DND_FILTER, nm.currentInterruptionFilter)
                    .putInt(KEY_PREV_POLICY_CATS, curPolicy.priorityCategories)
                    .putInt(KEY_PREV_POLICY_CALLS, curPolicy.priorityCallSenders)
                    .putInt(KEY_PREV_POLICY_MSGS, curPolicy.priorityMessageSenders)
                    .putInt(KEY_PREV_POLICY_VISUAL, curPolicy.suppressedVisualEffects)
                    .putBoolean(KEY_PREV_DND_SAVED, true)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    editor.putInt(KEY_PREV_POLICY_CONVERSATIONS, curPolicy.priorityConversationSenders)
                }
                editor.commit()
            }

            // Allow incoming calls (anyone), alarms (Tzofar/emergency sirens), and media (Spotify white noise).
            // Suppress visual notifications from blocked apps without suppressing full-screen call/siren alerts.
            val priorityCategories = NotificationManager.Policy.PRIORITY_CATEGORY_CALLS or
                NotificationManager.Policy.PRIORITY_CATEGORY_ALARMS or
                NotificationManager.Policy.PRIORITY_CATEGORY_MEDIA

            val suppressedVisual = NotificationManager.Policy.SUPPRESSED_EFFECT_LIGHTS or
                NotificationManager.Policy.SUPPRESSED_EFFECT_PEEK or
                NotificationManager.Policy.SUPPRESSED_EFFECT_STATUS_BAR or
                NotificationManager.Policy.SUPPRESSED_EFFECT_BADGE or
                NotificationManager.Policy.SUPPRESSED_EFFECT_AMBIENT or
                NotificationManager.Policy.SUPPRESSED_EFFECT_NOTIFICATION_LIST

            val policy = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                NotificationManager.Policy(
                    priorityCategories,
                    NotificationManager.Policy.PRIORITY_SENDERS_ANY,
                    NotificationManager.Policy.PRIORITY_SENDERS_STARRED,
                    suppressedVisual,
                    NotificationManager.Policy.CONVERSATION_SENDERS_NONE
                )
            } else {
                NotificationManager.Policy(
                    priorityCategories,
                    NotificationManager.Policy.PRIORITY_SENDERS_ANY,
                    NotificationManager.Policy.PRIORITY_SENDERS_STARRED,
                    suppressedVisual
                )
            }
            nm.notificationPolicy = policy
            nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
        } catch (_: Exception) {
        }
    }

    fun enforceDndIfOverridden(context: Context) {
        if (!isLocked(context)) return
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (!nm.isNotificationPolicyAccessGranted) return
            if (nm.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_ALL) {
                applyLockDnd(context)
            }
        } catch (_: Exception) {
        }
    }

    private fun restorePreviousDnd(context: Context) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (!nm.isNotificationPolicyAccessGranted) return
            val p = prefs(context)
            if (p.getBoolean(KEY_PREV_DND_SAVED, false)) {
                val cats = p.getInt(KEY_PREV_POLICY_CATS, NotificationManager.Policy.PRIORITY_CATEGORY_CALLS)
                val calls = p.getInt(KEY_PREV_POLICY_CALLS, NotificationManager.Policy.PRIORITY_SENDERS_ANY)
                val msgs = p.getInt(KEY_PREV_POLICY_MSGS, NotificationManager.Policy.PRIORITY_SENDERS_ANY)
                val visual = p.getInt(KEY_PREV_POLICY_VISUAL, 0)
                val prevPolicy = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val convs = p.getInt(
                        KEY_PREV_POLICY_CONVERSATIONS,
                        NotificationManager.Policy.CONVERSATION_SENDERS_IMPORTANT
                    )
                    NotificationManager.Policy(cats, calls, msgs, visual, convs)
                } else {
                    NotificationManager.Policy(cats, calls, msgs, visual)
                }
                nm.notificationPolicy = prevPolicy
                val savedFilter = p.getInt(KEY_PREV_DND_FILTER, NotificationManager.INTERRUPTION_FILTER_ALL)
                val safeFilter = if (savedFilter == NotificationManager.INTERRUPTION_FILTER_UNKNOWN) {
                    NotificationManager.INTERRUPTION_FILTER_ALL
                } else {
                    savedFilter
                }
                nm.setInterruptionFilter(safeFilter)
                p.edit().putBoolean(KEY_PREV_DND_SAVED, false).commit()
            } else {
                nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
            }
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun ensureDefaultWhitelist(context: Context) {
        val p = prefs(context)
        if (!p.getBoolean(KEY_WHITELIST_INITIALIZED, false)) {
            resetWhitelistToDefaults(context)
            return
        }
        // If user installed Notes.apk AFTER opening Peace for the first time, auto-add it once.
        if (!p.getBoolean(KEY_NOTES_AUTO_ADDED, false)) {
            if (context.packageManager.getLaunchIntentForPackage(NOTES_PACKAGE_NAME) != null) {
                val current = p.getStringSet(KEY_WHITELIST, emptySet())?.toMutableSet() ?: mutableSetOf()
                current.add(NOTES_PACKAGE_NAME)
                val immutable = current.toSet()
                cachedWhitelist = immutable
                p.edit()
                    .putStringSet(KEY_WHITELIST, immutable)
                    .putBoolean(KEY_NOTES_AUTO_ADDED, true)
                    .apply()
            }
        }
    }

    @Synchronized
    fun resetWhitelistToDefaults(context: Context) {
        val pm = context.packageManager
        val installedLaunchables = getLaunchablePackages(pm)
        val selected = mutableSetOf<String>()
        for (pkg in installedLaunchables) {
            if (pkg in DEFAULT_WHITELIST_PACKAGES || isEmergencyAlertPackage(pkg)) {
                selected.add(pkg)
            }
        }
        val immutable = selected.toSet()
        cachedWhitelist = immutable
        prefs(context).edit()
            .putStringSet(KEY_WHITELIST, immutable)
            .putBoolean(KEY_WHITELIST_INITIALIZED, true)
            .putBoolean(KEY_NOTES_AUTO_ADDED, NOTES_PACKAGE_NAME in immutable)
            .apply()
    }

    @Synchronized
    fun getWhitelist(context: Context): Set<String> {
        cachedWhitelist?.let { return it }
        ensureDefaultWhitelist(context)
        val loaded = prefs(context).getStringSet(KEY_WHITELIST, emptySet())?.toSet() ?: emptySet()
        cachedWhitelist = loaded
        return loaded
    }

    @Synchronized
    fun setWhitelist(context: Context, packages: Set<String>) {
        // Never allow modifying whitelist while locked
        if (isLocked(context)) return
        val immutable = packages.toSet()
        cachedWhitelist = immutable
        val editor = prefs(context).edit()
            .putStringSet(KEY_WHITELIST, immutable)
            .putBoolean(KEY_WHITELIST_INITIALIZED, true)
        val p = prefs(context)
        if (!p.getBoolean(KEY_NOTES_AUTO_ADDED, false) &&
            context.packageManager.getLaunchIntentForPackage(NOTES_PACKAGE_NAME) != null
        ) {
            // Respect explicit user choice once Notes is installed
            editor.putBoolean(KEY_NOTES_AUTO_ADDED, true)
        }
        editor.apply()
    }

    fun isPackageAllowed(context: Context, packageName: String): Boolean {
        if (packageName in ALWAYS_ALLOWED_SYSTEM_PACKAGES) return true
        if (isEmergencyAlertPackage(packageName)) return true
        return packageName in getWhitelist(context)
    }

    fun isEmergencyAlertPackage(packageName: String): Boolean {
        val lower = packageName.lowercase(Locale.ROOT)
        return lower.contains("tzofar") ||
            lower.contains("redalert") ||
            lower.contains("oref") ||
            lower.contains("meserhadash") ||
            lower.contains("cumta")
    }

    fun isCallNotificationPackage(packageName: String): Boolean {
        val lower = packageName.lowercase(Locale.ROOT)
        return lower.contains("dialer") ||
            lower.contains("incallui") ||
            lower.contains("telephonyui") ||
            lower.contains("telecom") ||
            lower == "com.android.phone"
    }

    fun getLaunchablePackages(pm: PackageManager): Set<String> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
        return resolved.map { it.activityInfo.packageName }.toSet()
    }

    fun formatDuration(ms: Long): String {
        val totalSeconds = (ms.coerceAtLeast(0L) + 999L) / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
    }

    fun formatDurationShort(ms: Long): String {
        val totalSeconds = (ms.coerceAtLeast(0L) + 999L) / 1000L
        if (totalSeconds < 60L) {
            return "$totalSeconds שניות"
        }
        val totalMinutes = (totalSeconds + 59L) / 60L
        val hours = totalMinutes / 60L
        val minutes = totalMinutes % 60L
        return String.format(Locale.US, "%02d:%02d", hours, minutes)
    }
}
