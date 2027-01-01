package com.maya.assistant

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.concurrent.CopyOnWriteArrayList

class MayaNotificationService : NotificationListenerService() {
    companion object {
        var instance: MayaNotificationService? = null
        val recent = CopyOnWriteArrayList<String>()
        var onNewNotif: ((String) -> Unit)? = null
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
        onNewNotif?.invoke(entry)
    }
}
