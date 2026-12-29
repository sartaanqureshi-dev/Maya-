package com.maya.assistant

import android.app.*
import android.content.*
import android.os.Build
import androidx.core.app.NotificationCompat

class MayaReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val msg = intent.getStringExtra("msg") ?: "Usama, aapka scheduled reminder!"
        val id = intent.getIntExtra("id", 200)
        val chId = "maya_rem_ch"
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(NotificationChannel(chId, "MAYA Reminders", NotificationManager.IMPORTANCE_HIGH))
        }
        val pi = PendingIntent.getActivity(
            context, id,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(context, chId)
            .setSmallIcon(R.drawable.ic_maya)
            .setContentTitle("MAYA Reminder")
            .setContentText(msg)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        nm.notify(id, notif)
    }

    companion object {
        fun schedule(context: Context, id: Int, triggerAtMillis: Long, msg: String) {
            try {
                val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val it = Intent(context, MayaReminderReceiver::class.java).putExtra("msg", msg).putExtra("id", id)
                val pi = PendingIntent.getBroadcast(context, id, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
            } catch (_: Throwable) {}
        }
    }
}
