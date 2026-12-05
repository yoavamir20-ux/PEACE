package com.yoav.zenlock.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.yoav.zenlock.data.LockManager
import com.yoav.zenlock.service.LockForegroundService
import com.yoav.zenlock.ui.LockScreenActivity

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        when (action) {
            Intent.ACTION_SHUTDOWN,
            "android.intent.action.QUICKBOOT_POWEROFF" -> {
                try {
                    LockManager.checkpoint(context, sync = true)
                } catch (_: Exception) {
                }
            }

            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                try {
                    val remaining = LockManager.updateAndGetRemainingMs(context)
                    if (remaining > 0L) {
                        LockManager.applyLockDnd(context)
                        LockManager.scheduleExpiryAlarm(context, remaining)
                        try {
                            LockForegroundService.start(context)
                        } catch (_: Exception) {
                            // AccessibilityService enforces lock immediately if FGS start is restricted at boot.
                        }
                        try {
                            val lockIntent = Intent(context, LockScreenActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                            }
                            context.startActivity(lockIntent)
                        } catch (_: Exception) {
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }
    }
}
