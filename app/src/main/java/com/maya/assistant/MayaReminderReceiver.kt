package com.maya.assistant

import android.app.*
import android.content.*
import android.os.Build
import androidx.core.app.NotificationCompat
import java.util.Calendar

class MayaReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val kind = intent.getStringExtra("kind") ?: "REMINDER"
        val id = intent.getIntExtra("id", 200)
        val (title, msg) = when (kind) {
            "MORNING" -> "☀️ Good Morning Usama!" to "Subah ho gayi hai! Uth jao, aaj ka weather aur Daily Briefing sun lo."
            "NIGHT" -> "🌙 Raat Bohat Ho Gayi" to "Usama kafi der ho gayi hai, ab phone side par rakh kar sukoon se so jao ❤️"
            else -> "MAYA Reminder" to (intent.getStringExtra("msg") ?: "Usama, aapka scheduled reminder!")
        }
        val chId = "maya_rem_ch"
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(NotificationChannel(chId, "MAYA Reminders", NotificationManager.IMPORTANCE_HIGH))
        }
        val pi = PendingIntent.getActivity(
            context, id,
            Intent(context, MainActivity::class.java).putExtra("routine_kind", kind).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(context, chId)
            .setSmallIcon(R.drawable.ic_maya)
            .setContentTitle(title)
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
                val it = Intent(context, MayaReminderReceiver::class.java).putExtra("msg", msg).putExtra("id", id).putExtra("kind", "REMINDER")
                val pi = PendingIntent.getBroadcast(context, id, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
            } catch (_: Throwable) {}
        }

        fun scheduleDailyRoutines(context: Context) {
            scheduleDailyAt(context, 901, 8, 0, "MORNING")
            scheduleDailyAt(context, 902, 1, 30, "NIGHT")
        }

        private fun scheduleDailyAt(context: Context, id: Int, hour: Int, min: Int, kind: String) {
            try {
                val cal = Calendar.getInstance().apply {
                    set(Calendar.HOUR_OF_DAY, hour); set(Calendar.MINUTE, min); set(Calendar.SECOND, 0)
                    if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
                }
                val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val it = Intent(context, MayaReminderReceiver::class.java).putExtra("id", id).putExtra("kind", kind)
                val pi = PendingIntent.getBroadcast(context, id, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                am.setInexactRepeating(AlarmManager.RTC_WAKEUP, cal.timeInMillis, AlarmManager.INTERVAL_DAY, pi)
            } catch (_: Throwable) {}
        }
    }
}
