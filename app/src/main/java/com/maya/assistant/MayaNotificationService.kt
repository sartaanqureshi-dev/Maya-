package com.maya.assistant

import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

class MayaNotificationService : NotificationListenerService() {
    companion object {
        var instance: MayaNotificationService? = null
        val recent = CopyOnWriteArrayList<String>()
        val replyTargets = ConcurrentHashMap<String, Pair<PendingIntent, Array<RemoteInput>>>()
        @Volatile var lastReplyKey = ""
        var onNewNotif: ((String) -> Unit)? = null

        fun replyToNotification(ctx: Context, targetName: String, message: String): String {
            if (message.isBlank()) return "Reply message khali hai."
            val q = targetName.trim().lowercase()
            val key = if (q.isNotBlank()) replyTargets.keys.firstOrNull { it.lowercase().contains(q) } ?: lastReplyKey else lastReplyKey
            val pair = replyTargets[key] ?: return "Reply karne ke liye koi active notification nahi mili."
            return try {
                val (pi, inputs) = pair
                val intent = Intent()
                val bundle = Bundle().apply { for (ri in inputs) putCharSequence(ri.resultKey, message) }
                RemoteInput.addResultsToIntent(inputs, intent, bundle)
                pi.send(ctx, 0, intent)
                "Background me '$key' ko reply bhej diya: $message"
            } catch (e: Throwable) { "Reply failed: ${e.message}" }
        }
    }

    override fun onListenerConnected() { super.onListenerConnected(); instance = this }
    override fun onListenerDisconnected() { instance = null; super.onListenerDisconnected() }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName ?: return
        if (pkg == "com.usama.mayaai" || pkg == "android" || pkg == "com.android.systemui") return
        val ex = sbn.notification?.extras ?: return
        val title = ex.getString("android.title")?.trim() ?: ""
        val text = ex.getCharSequence("android.text")?.toString()?.trim() ?: ""
        if (title.isBlank() && text.isBlank()) return
        val app = pkg.substringAfterLast('.')
        val entry = "[$app] $title: $text"
        recent.add(0, entry)
        while (recent.size > 10) recent.removeAt(recent.size - 1)
        sbn.notification?.actions?.forEach { act ->
            val ris = act.remoteInputs
            if (act.actionIntent != null && ris != null && ris.isNotEmpty()) {
                val k = "$app:$title"
                replyTargets[k] = Pair(act.actionIntent, ris)
                lastReplyKey = k
            }
        }
        onNewNotif?.invoke(entry)
    }
}
