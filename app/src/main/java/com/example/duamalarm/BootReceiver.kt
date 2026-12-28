package com.example.duamalarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            AlarmStore.load(context).forEach {
                AlarmScheduler.schedule(context, it.day, it.hour, it.minute)
            }
        }
    }
}
