package com.cloudlite.phone

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent?) {
        if (Store.hasPassword(c)) {
            try { c.startForegroundService(Intent(c, CloudService::class.java)) } catch (e: Exception) { }
        }
    }
}
