package com.maya.assistant

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.*
import android.provider.Settings
import android.view.*
import android.widget.TextView
import androidx.core.app.NotificationCompat
import kotlin.math.sqrt

class MayaVoiceService : Service(), SensorEventListener {
    companion object {
        var onBubbleTap: (() -> Unit)? = null
        var onBubbleDoubleTap: (() -> Unit)? = null
        var onShakeWake: (() -> Unit)? = null
        @Volatile var shakeEnabled = false
        var instance: MayaVoiceService? = null
    }
    private var wm: WindowManager? = null
    private var bubbleView: TextView? = null
    private val tapHandler = Handler(Looper.getMainLooper())
    private var lastTapMs = 0L
    private var singleTapRunnable: Runnable? = null
    private var sensorMgr: SensorManager? = null
    private var lastShakeHitMs = 0L
    private var lastWakeTriggerMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        instance = this
        if (intent?.action == "STOP") {
            removeBubble(); stopShakeSensor()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE)
            else @Suppress("DEPRECATION") stopForeground(true)
            stopSelf()
            return START_NOT_STICKY
        }
        val chId = "maya_voice_ch"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(chId, "MAYA Live Assistant", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(this, chId)
            .setContentTitle("MAYA AI Live")
            .setContentText("Tap: Mute • Double-Tap: See Screen • Hold: Open")
            .setSmallIcon(R.drawable.ic_maya)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(101, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        else startForeground(101, notif)
        if (Settings.canDrawOverlays(this) && bubbleView == null) showBubble()
        refreshShakeSensor()
        return START_STICKY
    }

    fun refreshShakeSensor() {
        if (shakeEnabled) {
            if (sensorMgr == null) sensorMgr = getSystemService(SENSOR_SERVICE) as? SensorManager
            sensorMgr?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sensorMgr?.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        } else stopShakeSensor()
    }

    private fun stopShakeSensor() { try { sensorMgr?.unregisterListener(this) } catch (_: Throwable) {} }

    override fun onSensorChanged(ev: SensorEvent?) {
        if (!shakeEnabled || ev == null) return
        val g = sqrt(ev.values[0]*ev.values[0] + ev.values[1]*ev.values[1] + ev.values[2]*ev.values[2]) / SensorManager.GRAVITY_EARTH
        val now = System.currentTimeMillis()
        if (g > 2.65f) {
            if (now - lastShakeHitMs in 150L..900L && now - lastWakeTriggerMs > 4000L) {
                lastWakeTriggerMs = now; lastShakeHitMs = 0L
                onShakeWake?.invoke()
            } else lastShakeHitMs = now
        }
    }
    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    fun updateBubbleState(muted: Boolean, speaking: Boolean, customText: String? = null) {
        bubbleView?.post {
            val stroke = when {
                customText != null -> "#00E676"
                muted -> "#FF3B5C"
                speaking -> "#9D4EDD"
                else -> "#00EAFF"
            }
            bubbleView?.text = customText ?: if (muted) "MUTE" else "MAYA"
            bubbleView?.setTextColor(Color.parseColor(stroke))
            (bubbleView?.background as? GradientDrawable)?.setStroke(5, Color.parseColor(stroke))
        }
    }

    private fun showBubble() {
        try {
            wm = getSystemService(WINDOW_SERVICE) as WindowManager
            val tv = TextView(this).apply {
                text = "MAYA"; textSize = 11f
                setTextColor(Color.parseColor("#00EAFF"))
                gravity = Gravity.CENTER; typeface = Typeface.DEFAULT_BOLD
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#E6040A14"))
                    setStroke(5, Color.parseColor("#00EAFF"))
                }
            }
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
            val size = (58 * resources.displayMetrics.density).toInt()
            val params = WindowManager.LayoutParams(size, size, type, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT).apply {
                gravity = Gravity.TOP or Gravity.START; x = 40; y = 260
            }
            var ix = 0; var iy = 0; var tx = 0f; var ty = 0f
            tv.setOnTouchListener { _, ev ->
                when (ev.action) {
                    MotionEvent.ACTION_DOWN -> { ix = params.x; iy = params.y; tx = ev.rawX; ty = ev.rawY; true }
                    MotionEvent.ACTION_MOVE -> { params.x = ix + (ev.rawX - tx).toInt(); params.y = iy + (ev.rawY - ty).toInt(); try { wm?.updateViewLayout(tv, params) } catch (_: Exception) {}; true }
                    MotionEvent.ACTION_UP -> {
                        if (Math.abs(ev.rawX - tx) < 12 && Math.abs(ev.rawY - ty) < 12) {
                            val now = System.currentTimeMillis()
                            if (now - lastTapMs < 320L) {
                                singleTapRunnable?.let { tapHandler.removeCallbacks(it) }
                                lastTapMs = 0L; onBubbleDoubleTap?.invoke()
                            } else {
                                lastTapMs = now
                                val r = Runnable { onBubbleTap?.invoke() }
                                singleTapRunnable = r; tapHandler.postDelayed(r, 330L)
                            }
                        }
                        true
                    }
                    else -> false
                }
            }
            tv.setOnLongClickListener { startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)); true }
            wm?.addView(tv, params); bubbleView = tv
        } catch (_: Exception) {}
    }

    private fun removeBubble() { try { bubbleView?.let { wm?.removeView(it) } } catch (_: Exception) {}; bubbleView = null }
    override fun onDestroy() { stopShakeSensor(); removeBubble(); instance = null; super.onDestroy() }
}
