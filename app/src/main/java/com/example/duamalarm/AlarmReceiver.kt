package com.example.duamalarm

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val dayOrd = intent.getIntExtra("day", -1)
        val hour = intent.getIntExtra("hour", 8)
        val minute = intent.getIntExtra("minute", 0)
        val day = Day.values().getOrNull(dayOrd) ?: return

        showNotification(context, day, hour, minute)
        AlarmScheduler.schedule(context, day, hour, minute)
    }

    private fun showNotification(context: Context, day: Day, hour: Int, minute: Int) {
        val nm = NotificationManagerCompat.from(context)
        val channelId = "shift_alarm"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId, "منبهات الدوام", NotificationManager.IMPORTANCE_HIGH
            ).apply {
                enableVibration(true)
                val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                setSound(uri, attrs)
            }
            nm.createNotificationChannel(channel)
        }

        val notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("⏰ دوام ${day.label}")
            .setContentText("الوقت الآن ${"%02d:%02d".format(hour, minute)}")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setAutoCancel(true)
            .build()

        try { nm.notify(day.ordinal + 100, notification) } catch (e: SecurityException) { }
    }
}
