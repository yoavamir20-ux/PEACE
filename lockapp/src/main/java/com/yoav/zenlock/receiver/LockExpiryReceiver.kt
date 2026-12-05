package com.yoav.zenlock.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.yoav.zenlock.data.LockManager

class LockExpiryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        // Evaluating updateAndGetRemainingMs automatically clears lock & restores DND if expired,
        // or reschedules the alarm if remaining time > 0.
        val remaining = LockManager.updateAndGetRemainingMs(context)
        if (remaining > 0L) {
            LockManager.scheduleExpiryAlarm(context, remaining)
        }
    }
}
