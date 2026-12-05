package com.yoav.zenlock.receiver

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent
import com.yoav.zenlock.data.LockManager

class LockDeviceAdminReceiver : DeviceAdminReceiver() {
    override fun onDisableRequested(context: Context, intent: Intent): CharSequence {
        return if (LockManager.isLocked(context)) {
            "הטלפון נעול כרגע. לא ניתן לבטל הגנה זו עד סיום הטיימר."
        } else {
            "ביטול מנהל המכשיר יאפשר להסיר את Peace."
        }
    }
}
