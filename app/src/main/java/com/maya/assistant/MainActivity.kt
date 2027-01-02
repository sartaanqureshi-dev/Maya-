package com.maya.assistant

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.hardware.camera2.*
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.*
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.Settings
import android.speech.*
import android.speech.tts.TextToSpeech
import android.util.Base64
import android.webkit.*
import android.widget.FrameLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {
    private lateinit var webView: WebView
    private lateinit var sec: MayaSecureStorage
    private lateinit var db: MayaDbHelper
    private var liveClient: MayaLiveClient? = null
    private var faceEngine: MayaFaceEngine? = null
    private var offlineTts: TextToSpeech? = null
    private var netCb: ConnectivityManager.NetworkCallback? = null
    private var wakeRec: SpeechRecognizer? = null

    private var cachedWeather = "PK 22°C"
    private var cachedCity = "Pakistan"
    private var cachedTemp = "22°C"
    private var mutedFlag = false
    private var voiceLockFlag = false
    private var wakeWordFlag = false
    private var isWaking = false
    private var lastStateJson = ""
    private var lastOwnerGreetMs = 0L
    private var lastNoFaceMs = 0L
    @Volatile private var waveMuteOn = false
    private var lastAwarenessPulseMs = 0L
    private var lastProactiveSpeakMs = 0L
    private var lastNotifPulseMs = 0L
    private var awayMinutesAtOpen = 0L
    private var pendingRoutine = ""
    private var turnCounter = 0
    private var lastExtractMs = 0L
    @Volatile private var watchScreenOn = false
    private val watchHandler = Handler(Looper.getMainLooper())

    @Volatile private var awarenessOn = true
    @Volatile private var gesturesOn = true
    @Volatile private var liveCamStream = true
    private val camStreamHandler = Handler(Looper.getMainLooper())

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res[Manifest.permission.CAMERA] == true) faceEngine?.start(this)
        if (res[Manifest.permission.RECORD_AUDIO] == true) runOnUiThread { webView.evaluateJavascript("window.tryAutoLive && window.tryAutoLive()", null) }
    }

    private val imgLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) Thread {
            try {
                val bmp = android.graphics.BitmapFactory.decodeStream(contentResolver.openInputStream(uri)) ?: return@Thread
                val sc = Bitmap.createScaledBitmap(bmp, 300, 300, true)
                val out = ByteArrayOutputStream(); sc.compress(Bitmap.CompressFormat.JPEG, 90, out)
                val b64 = "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                runOnUiThread { webView.evaluateJavascript("window.setCustomAvatar(${JSONObject.quote(b64)})", null) }
            } catch (_: Throwable) {}
        }.start()
    }

    private val docLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) Thread {
            try {
                val bmp = android.graphics.BitmapFactory.decodeStream(contentResolver.openInputStream(uri)) ?: return@Thread
                val r = minOf(1024f / bmp.width, 1024f / bmp.height, 1f)
                val sc = Bitmap.createScaledBitmap(bmp, (bmp.width * r).toInt().coerceAtLeast(1), (bmp.height * r).toInt().coerceAtLeast(1), true)
                val out = ByteArrayOutputStream(); sc.compress(Bitmap.CompressFormat.JPEG, 85, out)
                if (sc != bmp) bmp.recycle()
                val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                runOnUiThread { webView.evaluateJavascript("window.onMayaEvent('sys','📄 Photo/Doc Maya ko bheja gaya...')", null) }
                if (liveClient?.isRunning() == true) {
                    liveClient?.sendImageFrame(b64)
                    liveClient?.sendText("Usama ne ek document/photo bheja hai. Isme jo likha hai parh kar Roman Urdu me samjhao.")
                } else {
                    val gKey = sec.getSecret("gemini_key")
                    if (gKey.isNotBlank()) {
                        val ans = MayaBridge().callRestSearchOrChat(gKey, "Is photo/document me jo likha hai parh kar Roman Urdu me samjhao.", false, b64)
                        db.addMessage("maya", ans)
                        runOnUiThread { webView.evaluateJavascript("window.onMayaEvent('maya',${JSONObject.quote(ans)})", null) }
                    }
                }
            } catch (_: Throwable) {}
        }.start()
    }

    private val backupExportLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) Thread {
            try {
                contentResolver.openOutputStream(uri)?.use { it.write(db.exportBackupJson().toByteArray()) }
                runOnUiThread { webView.evaluateJavascript("window.onMayaEvent('sys','💾 Backup file save ho gayi!')", null) }
            } catch (_: Throwable) {}
        }.start()
    }

    private val backupRestoreLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) Thread {
            try {
                val raw = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: ""
                val cnt = db.importBackupJson(raw)
                runOnUiThread { webView.evaluateJavascript("window.onMayaEvent('sys',${JSONObject.quote("📥 $cnt items restore ho gaye!")})", null) }
            } catch (_: Throwable) {}
        }.start()
    }

    private val memoryFilesLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) Thread { importLifeMemoryFiles(uris) }.start()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sec = MayaSecureStorage(this); db = MayaDbHelper(this)
        val prevTs = db.getMeta("last_active_ts", "0").toLongOrNull() ?: 0L
        pendingRoutine = intent?.getStringExtra("routine_kind") ?: ""
        awayMinutesAtOpen = if (prevTs > 0L) ((System.currentTimeMillis() - prevTs) / 60000L).coerceAtLeast(0L) else 0L
        db.setMeta("last_active_ts", System.currentTimeMillis().toString())

        try { window.statusBarColor = Color.parseColor("#040c1a"); window.navigationBarColor = Color.parseColor("#030814") } catch (_: Throwable) {}
        val root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#030814")) }
        webView = WebView(this); root.addView(webView); setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom); insets
        }
        webView.settings.apply { javaScriptEnabled = true; domStorageEnabled = true; allowFileAccess = true }
        webView.webViewClient = WebViewClient()
        webView.addJavascriptInterface(MayaBridge(), "MayaNative")
        webView.loadUrl("file:///android_asset/maya_hud.html")

        faceEngine = MayaFaceEngine(this, db,
            onState = { st, smile, b64 ->
                runOnUiThread { webView.evaluateJavascript("window.onFaceUpdate(${JSONObject.quote(st)},$smile)", null) }
                val now = System.currentTimeMillis()
                if (st == "NO_FACE") lastNoFaceMs = now
                if (awarenessOn && (st == "OWNER_USAMA" || st == "FACE_UNENROLLED") && lastNoFaceMs > 0L && now - lastNoFaceMs > 120000L && now - lastOwnerGreetMs > 600000L && liveClient?.isRunning() == true) {
                    lastOwnerGreetMs = now; lastNoFaceMs = 0L
                    if (b64 != null) liveClient?.sendImageFrame(b64)
                    liveClient?.sendText("[AWARENESS_CAMERA: Usama thodi der baad camera ke samne wapas aaya hai. Chhoti natural baat karo, greeting repeat mat karo.]")
                } else if (awarenessOn && st == "UNKNOWN_FACE" && now - lastOwnerGreetMs > 90000L && liveClient?.isRunning() == true) {
                    lastOwnerGreetMs = now
                    if (b64 != null) liveClient?.sendImageFrame(b64)
                    liveClient?.sendText("[AWARENESS_CAMERA: Koi unknown shakhs Usama ke phone ko dekh raha hai. Narmi se pucho ke wo kaun hain.]")
                }
            },
            onEnrolled = { _, msg -> runOnUiThread { webView.evaluateJavascript("window.onMayaEvent('sys',${JSONObject.quote(msg)})", null) } },
            onGesture = { gesture -> handleCameraGesture(gesture) },
            onSceneChanged = { b64 ->
                val now = System.currentTimeMillis()
                if (awarenessOn && liveClient?.isRunning() == true && now - lastAwarenessPulseMs > 12000L) {
                    lastAwarenessPulseMs = now
                    liveClient?.sendImageFrame(b64)
                    if (now - lastProactiveSpeakMs > 75000L) {
                        lastProactiveSpeakMs = now
                        liveClient?.sendText("[AWARENESS_OBSERVATION: Look at the live camera frame right now. If Usama is smiling, filming you with a phone, holding something, or doing something new, react with ONE short playful natural line about what you actually see. Never say 'aa gaye'.]")
                    }
                }
            }
        )

        MayaNotificationService.onNewNotif = { entry ->
            val now = System.currentTimeMillis()
            if (awarenessOn && now - lastNotifPulseMs > 20000L) {
                lastNotifPulseMs = now
                if (liveClient?.isRunning() == true) {
                    runOnUiThread { webView.evaluateJavascript("window.onAwarenessState(${JSONObject.quote("Notif: $entry")})", null) }
                    Thread { liveClient?.sendText("[AWARENESS_DEVICE_EVENT: Nayi notification aayi: $entry. Usama ko inform karo aur poochho ke kya reply bhej doon (reply_notification tool use kar sakti ho).]") }.start()
                } else if (entry.lowercase().contains("whatsapp") || entry.lowercase().contains("call")) {
                    MayaVoiceService.instance?.updateBubbleState(mutedFlag, false, "MSG")
                    Handler(Looper.getMainLooper()).postDelayed({ MayaVoiceService.instance?.updateBubbleState(mutedFlag, false) }, 4500L)
                }
            }
            if (false) {
                lastNotifPulseMs = now
                runOnUiThread { webView.evaluateJavascript("window.onAwarenessState(${JSONObject.quote("Notif: $entry")})", null) }
                Thread { liveClient?.sendText("[AWARENESS_DEVICE_EVENT: Nayi notification aayi: $entry. Usama ko chhote jumle me inform karo.]") }.start()
            }
        }

        MayaAccessibilityService.onAppSwitched = { appName ->
            runOnUiThread { webView.evaluateJavascript("window.onAwarenessState(${JSONObject.quote("Active: $appName")})", null) }
        }

        MayaReminderReceiver.scheduleDailyRoutines(this)
        MayaVoiceService.onBubbleDoubleTap = {
            MayaVoiceService.instance?.updateBubbleState(mutedFlag, true, "EYE")
            Thread { MayaBridge().seeScreenNow() }.start()
        }
        MayaVoiceService.onShakeWake = {
            try { ToneGenerator(AudioManager.STREAM_MUSIC, 80).startTone(ToneGenerator.TONE_PROP_BEEP, 110) } catch (_: Throwable) {}
            if (wakeWordFlag && liveClient?.isRunning() != true) runOnUiThread { triggerWakeLive("") }
            else {
                mutedFlag = false; liveClient?.muted = false
                MayaVoiceService.instance?.updateBubbleState(false, false)
                runOnUiThread { webView.evaluateJavascript("window.setHoloStatus('Listening','listening')", null) }
            }
        }
        MayaVoiceService.onBubbleTap = {
            if (wakeWordFlag && liveClient?.isRunning() != true) runOnUiThread { triggerWakeLive("") }
            else { mutedFlag = !mutedFlag; liveClient?.muted = mutedFlag; MayaVoiceService.instance?.updateBubbleState(mutedFlag, false) }
        }
        fetchLiveWeather()
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            netCb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(n: Network) {
                    fetchLiveWeather()
                    if (liveClient?.isRunning() != true) runOnUiThread { webView.evaluateJavascript("window.tryAutoLive && window.tryAutoLive()", null) }
                }
                override fun onLost(n: Network) {
                    pushTelemetry(); runOnUiThread { webView.evaluateJavascript("window.setHoloStatus('Offline Mode','')", null) }
                }
            }
            cm.registerDefaultNetworkCallback(netCb!!)
        } catch (_: Throwable) {}

        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA, Manifest.permission.CALL_PHONE, Manifest.permission.READ_CONTACTS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) perms.add(Manifest.permission.POST_NOTIFICATIONS)
        try { permLauncher.launch(perms.toTypedArray()) } catch (_: Throwable) {}
    }

    private fun handleCameraGesture(gesture: String) {
        if (!gesturesOn) return
        val label = when (gesture) {
            "WAVE" -> {
                if (!waveMuteOn) return
                mutedFlag = !mutedFlag
                liveClient?.muted = mutedFlag
                MayaVoiceService.instance?.updateBubbleState(mutedFlag, false)
                runOnUiThread {
                    webView.evaluateJavascript("window.setHoloStatus(${JSONObject.quote(if (mutedFlag) "Mic Off" else "Listening")},${JSONObject.quote(if (mutedFlag) "muted" else "listening")})", null)
                }
                if (mutedFlag) "👋 Wave: Mic Muted" else "👋 Wave: Mic Active"
            }
            "HEAD_SHAKE" -> {
                liveClient?.interruptPlayback()
                "🙅 Head Shake: Interrupted"
            }
            "HEAD_NOD" -> {
                if (wakeWordFlag && liveClient?.isRunning() != true) runOnUiThread { triggerWakeLive("") }
                else if (liveClient?.isRunning() == true) Thread { liveClient?.sendText("[GESTURE: Usama ne haan me sar hilaya (nod).]") }.start()
                "🙂 Head Nod: Confirmed"
            }
            "SMILE" -> {
                val t = System.currentTimeMillis(); if (awarenessOn && liveClient?.isRunning() == true && t - lastProactiveSpeakMs > 40000L) { lastProactiveSpeakMs = t; Thread { liveClient?.sendText("[AWARENESS_SMILE: Usama abhi pyar se muskura raha hai! Chhoti si sweet/playful baat bolo.]") }.start() }
                "😊 Smile Detected"
            }
            else -> gesture
        }
        runOnUiThread { val fn = if (gesture == "SMILE") "window.onGestureSilently" else "window.onGestureDetected"; webView.evaluateJavascript("$fn(${JSONObject.quote(gesture)},${JSONObject.quote(label)})", null) }
    }

    private fun importLifeMemoryFiles(uris: List<Uri>) {
        val gKey = sec.getSecret("gemini_key")
        var savedCount = 0
        runOnUiThread { webView.evaluateJavascript("window.onMayaEvent('sys','📂 Files read ho rahi hain, memories extract ki ja rahi hain...')", null) }
        for (uri in uris) {
            try {
                val mime = contentResolver.getType(uri) ?: ""
                var rawText = ""
                if (mime.startsWith("image/")) {
                    val bmp = android.graphics.BitmapFactory.decodeStream(contentResolver.openInputStream(uri))
                    if (bmp != null && gKey.isNotBlank()) {
                        val r = minOf(1024f / bmp.width, 1024f / bmp.height, 1f)
                        val sc = Bitmap.createScaledBitmap(bmp, (bmp.width * r).toInt().coerceAtLeast(1), (bmp.height * r).toInt().coerceAtLeast(1), true)
                        val out = ByteArrayOutputStream(); sc.compress(Bitmap.CompressFormat.JPEG, 82, out)
                        if (sc != bmp) bmp.recycle()
                        val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                        rawText = MayaBridge().callRestSearchOrChat(gKey, "Extract key life facts or notes about Usama from this image in short bullet lines.", false, b64)
                    }
                } else if (mime == "application/pdf") {
                    contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                        PdfRenderer(pfd).use { renderer ->
                            val sb = StringBuilder()
                            for (p in 0 until minOf(4, renderer.pageCount)) {
                                renderer.openPage(p).use { page ->
                                    val bmp = Bitmap.createBitmap(page.width.coerceAtMost(1024), page.height.coerceAtMost(1400), Bitmap.Config.ARGB_8888)
                                    Canvas(bmp).drawColor(Color.WHITE)
                                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                    val out = ByteArrayOutputStream(); bmp.compress(Bitmap.CompressFormat.JPEG, 80, out); bmp.recycle()
                                    if (gKey.isNotBlank()) {
                                        val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                                        sb.append(MayaBridge().callRestSearchOrChat(gKey, "Read this PDF page and extract key personal memories/facts in short sentences.", false, b64)).append("\n")
                                    }
                                }
                            }
                            rawText = sb.toString()
                        }
                    }
                } else {
                    rawText = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }?.take(8000) ?: ""
                }

                if (rawText.isNotBlank()) {
                    val lines = if (gKey.isNotBlank()) {
                        val summary = MayaBridge().callRestSearchOrChat(gKey, "Is text se Usama ki life ki important memories/facts nikal kar har fact ek alag line me likho (bina numbering/bullets ke, sirf short Roman Urdu/English sentences):\n\n$rawText", false)
                        summary.lines()
                    } else rawText.lines()
                    for (line in lines) {
                        val clean = line.trim().removePrefix("-").removePrefix("*").trim()
                        if (clean.length in 5..220 && !clean.startsWith("Search/Chat error")) {
                            if (db.addMemory(clean, "imported")) savedCount++
                        }
                    }
                }
            } catch (_: Throwable) {}
        }
        runOnUiThread {
            webView.evaluateJavascript("window.onMayaEvent('sys',${JSONObject.quote("🧠 $savedCount life memories file se import ho gayin!")})", null)
            if (liveClient?.isRunning() == true) Thread { liveClient?.sendText("Usama ne abhi apni drive/files se $savedCount life memories import ki hain. Warmly acknowledge karo aur bolo ke aapne unki memories parh li hain.") }.start()
        }
    }
    override fun onResume() {
        super.onResume()
        val prevTs = db.getMeta("last_active_ts", "0").toLongOrNull() ?: 0L
        awayMinutesAtOpen = if (prevTs > 0L) ((System.currentTimeMillis() - prevTs) / 60000L).coerceAtLeast(0L) else 0L
        db.setMeta("last_active_ts", System.currentTimeMillis().toString())
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) faceEngine?.start(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val rk = intent.getStringExtra("routine_kind") ?: ""
        if (rk == "MORNING" && liveClient?.isRunning() == true) Thread { liveClient?.sendText("Subah ho gayi! Usama ne morning notification tap ki hai. Pyar se Good Morning aur aaj ka weather ($cachedWeather) batao.") }.start()
        else if (rk == "NIGHT" && liveClient?.isRunning() == true) Thread { liveClient?.sendText("Raat bohat ho gayi hai. Usama ko pyar se bolo ke ab phone rakh kar so jaye.") }.start()
        else if (rk.isNotBlank()) pendingRoutine = rk
    }

    override fun onPause() {
        if (turnCounter >= 3) { turnCounter = 0; Thread { MayaBridge().autoExtractMemories() }.start() }
        db.setMeta("last_active_ts", System.currentTimeMillis().toString())
        faceEngine?.stop()
        super.onPause()
    }

    override fun onDestroy() {
        wakeWordFlag = false; liveCamStream = false; camStreamHandler.removeCallbacksAndMessages(null); watchHandler.removeCallbacksAndMessages(null)
        try { netCb?.let { (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(it) } } catch (_: Throwable) {}
        try { wakeRec?.destroy() } catch (_: Throwable) {}
        try { offlineTts?.stop(); offlineTts?.shutdown() } catch (_: Throwable) {}
        faceEngine?.stop(); try { liveClient?.stop() } catch (_: Throwable) {}; super.onDestroy()
    }

    private fun isOnline(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun speakOffline(msg: String) {
        runOnUiThread {
            try {
                if (offlineTts == null) {
                    offlineTts = TextToSpeech(this) { st ->
                        if (st == TextToSpeech.SUCCESS) { offlineTts?.language = Locale("en", "US"); offlineTts?.speak(msg, TextToSpeech.QUEUE_FLUSH, null, "OFF") }
                    }
                } else offlineTts?.speak(msg, TextToSpeech.QUEUE_FLUSH, null, "OFF")
            } catch (_: Throwable) {}
        }
    }

    private fun fetchLiveWeather() {
        Thread {
            try {
                var lat = 31.5204; var lon = 74.3587; var city = "PK"
                try { val ip = JSONObject(URL("https://ipapi.co/json/").readText()); lat = ip.optDouble("latitude", lat); lon = ip.optDouble("longitude", lon); city = ip.optString("city", city) } catch (_: Exception) {}
                val w = JSONObject(URL("https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&current_weather=true").readText()).getJSONObject("current_weather")
                cachedCity = city; cachedTemp = "${w.getDouble("temperature").toInt()}°C"; cachedWeather = "$city $cachedTemp"; pushTelemetry()
            } catch (_: Exception) {}
        }.start()
    }

    private fun pushTelemetry() {
        try {
            val bat = (getSystemService(Context.BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            val net = when { caps == null -> "OFF"; caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"; caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "4G/5G"; else -> "ON" }
            val payload = JSONObject().apply { put("battery", bat); put("network", net); put("weather", cachedWeather); put("city", cachedCity); put("temp", cachedTemp); put("model", Build.MODEL); put("androidVer", "Android " + Build.VERSION.RELEASE) }.toString()
            runOnUiThread { webView.evaluateJavascript("window.onTelemetryUpdate(${JSONObject.quote(payload)})", null) }
        } catch (_: Throwable) {}
    }

    private fun isMayaWord(t: String): Boolean = listOf("maya","maiya","mayaa","meya","maia","miya","مایا","مایہ","مايا","میاں").any { t.lowercase().contains(it) }

    private fun startStandbyWake() {
        wakeWordFlag = true; isWaking = false; liveClient?.stop()
        try { ContextCompat.startForegroundService(this, Intent(this, MayaVoiceService::class.java)) } catch (_: Throwable) {}
        runOnUiThread { webView.evaluateJavascript("window.setHoloStatus('Waiting for Maya','')", null) }
        Handler(Looper.getMainLooper()).postDelayed({ listenForWakeWord() }, 300)
    }

    private fun listenForWakeWord() {
        if (!wakeWordFlag || isWaking || liveClient?.isRunning() == true) return
        runOnUiThread {
            try {
                if (!SpeechRecognizer.isRecognitionAvailable(this)) return@runOnUiThread
                try { wakeRec?.destroy() } catch (_: Throwable) {}
                wakeRec = SpeechRecognizer.createSpeechRecognizer(this)
                wakeRec?.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(p: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(v: Float) {}
                    override fun onBufferReceived(b: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onError(e: Int) { if (wakeWordFlag && !isWaking && liveClient?.isRunning() != true && e != SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) Handler(Looper.getMainLooper()).postDelayed({ listenForWakeWord() }, if (e==8||e==5) 1400L else 550L) }
                    override fun onPartialResults(b: Bundle?) { checkWakeList(b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)) }
                    override fun onResults(b: Bundle?) { if (!checkWakeList(b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)) && wakeWordFlag && !isWaking) Handler(Looper.getMainLooper()).postDelayed({ listenForWakeWord() }, 400L) }
                    override fun onEvent(t: Int, p: Bundle?) {}
                })
                wakeRec?.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM); putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN"); putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true); putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                })
            } catch (_: Throwable) {}
        }
    }

    private fun checkWakeList(list: ArrayList<String>?): Boolean {
        if (isWaking || list == null) return false
        val hit = list.firstOrNull { isMayaWord(it) } ?: return false
        triggerWakeLive(hit.replace(Regex("(?i)(hey|ok|hello|hi)?\\s*(maya|maiya|mayaa|meya|maia|miya|مایا|مایہ|مايا|میاں)[,\\s]*"), "").trim())
        return true
    }

    private fun triggerWakeLive(cmd: String) {
        if (isWaking) return; isWaking = true
        try { ToneGenerator(AudioManager.STREAM_MUSIC, 85).startTone(ToneGenerator.TONE_PROP_BEEP, 130) } catch (_: Throwable) {}
        try { wakeRec?.cancel(); wakeRec?.destroy() } catch (_: Throwable) {}; wakeRec = null
        Handler(Looper.getMainLooper()).postDelayed({
            val gKey = sec.getSecret("gemini_key")
            if (gKey.isNotBlank()) MayaBridge().startLiveInternal(gKey, lastStateJson.ifBlank { "{\"charCfg\":{\"userName\":\"Usama\",\"age\":\"21\"},\"camOn\":true}" }, cmd)
        }, 200)
    }

    inner class MayaBridge {
        @JavascriptInterface fun refreshTelemetry() = pushTelemetry()
        @JavascriptInterface fun fetchThreeThings() {
            Thread {
                val tds = db.getTodosJson()
                val pending = (0 until tds.length()).count { !tds.getJSONObject(it).optBoolean("done", false) }
                val topTask = if (pending > 0) tds.getJSONObject(0).optString("task") else "Koi pending task nahi — chill day"
                val mem = db.getMemoriesSummary().lines().firstOrNull { it.isNotBlank() }?.removePrefix("- ")?.take(38) ?: "Apna khayal rakho"
                val arr = JSONArray().put("• Weather: $cachedWeather").put("• Task: $topTask").put("• Note: $mem")
                val cached = db.getMeta("three_things_cache", "")
                val cachedTs = db.getMeta("three_things_ts", "0").toLongOrNull() ?: 0L
                if (cached.isNotBlank() && System.currentTimeMillis() - cachedTs < 3600000L) {
                    runOnUiThread { webView.evaluateJavascript("window.onThreeThings && window.onThreeThings($cached)", null) }
                    return@Thread
                }
                runOnUiThread { webView.evaluateJavascript("window.onThreeThings && window.onThreeThings(${arr})", null) }
                val gKey = sec.getSecret("gemini_key")
                if (gKey.isNotBlank() && isOnline()) {
                    val res = callRestSearchOrChat(gKey, "Create 3 very short daily bullet points (max 6 words each) for Usama today. Weather=$cachedWeather, PendingTasks=$pending ($topTask), Memory=$mem. Output ONLY 3 lines, no numbering.", false)
                    val lines = res.lines().map { it.trim().removePrefix("-").removePrefix("*").trim() }.filter { it.length in 5..55 && !it.startsWith("Search/Chat") }.take(3)
                    if (lines.size >= 2) {
                        val aiArr = JSONArray(); lines.forEach { aiArr.put("• $it") }
                        db.setMeta("three_things_cache", aiArr.toString())
                        db.setMeta("three_things_ts", System.currentTimeMillis().toString())
                        runOnUiThread { webView.evaluateJavascript("window.onThreeThings && window.onThreeThings($aiArr)", null) }
                    }
                }
            }.start()
        }
        @JavascriptInterface fun hasGeminiKey(): Boolean = sec.hasSecret("gemini_key")
        @JavascriptInterface fun saveGeminiKey(k: String) { sec.saveSecret("gemini_key", k.trim()) }
        @JavascriptInterface fun saveBackupKey(k: String) { sec.saveSecret("gemini_key_2", k.trim()) }
        @JavascriptInterface fun exportBackup() { runOnUiThread { try { backupExportLauncher.launch("MAYA_Backup.json") } catch (_: Throwable) {} } }
        @JavascriptInterface fun restoreBackup() { runOnUiThread { try { backupRestoreLauncher.launch(arrayOf("application/json", "text/*")) } catch (_: Throwable) {} } }
        @JavascriptInterface fun setWatchScreenMode(on: Boolean) {
            watchScreenOn = on; watchHandler.removeCallbacksAndMessages(null)
            if (on) watchHandler.postDelayed(object : Runnable { override fun run() { if (watchScreenOn && liveClient?.isRunning() == true) Thread { captureScreenSync()?.let { liveClient?.sendImageFrame(it) } }.start(); if (watchScreenOn) watchHandler.postDelayed(this, 6000L) } }, 2000L)
        }
        @JavascriptInterface fun pickAvatar() { runOnUiThread { try { imgLauncher.launch("image/*") } catch (_: Throwable) {} } }
        @JavascriptInterface fun pickDocToRead() { runOnUiThread { try { docLauncher.launch("image/*") } catch (_: Throwable) {} } }
        @JavascriptInterface fun pickMemoryFiles() { runOnUiThread { try { memoryFilesLauncher.launch(arrayOf("text/*", "application/pdf", "application/json", "image/*")) } catch (_: Throwable) {} } }
        @JavascriptInterface fun openDialer() { try { startActivity(Intent(Intent.ACTION_DIAL).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Throwable) {} }
        @JavascriptInterface fun enrollOwnerFace() { faceEngine?.startEnrollment(); runOnUiThread { webView.evaluateJavascript("window.onMayaEvent('sys','📸 Camera ki taraf 2 sec dekhein...')", null) } }
        @JavascriptInterface fun setCameraActive(on: Boolean) { runOnUiThread { if (on) faceEngine?.start(this@MainActivity) else faceEngine?.stop() } }
        @JavascriptInterface fun setLiveMute(m: Boolean) { mutedFlag = m; liveClient?.muted = m; MayaVoiceService.instance?.updateBubbleState(m, false); runOnUiThread { webView.evaluateJavascript("window.setHoloStatus(${JSONObject.quote(if (m) "Mic Off" else "Listening")},${JSONObject.quote(if (m) "muted" else "listening")})", null) } }
        @JavascriptInterface fun setVoiceLock(on: Boolean) { voiceLockFlag = on; liveClient?.ownerVoiceOnly = on }
        @JavascriptInterface fun setAwarenessMode(on: Boolean) { awarenessOn = on; runOnUiThread { webView.evaluateJavascript("window.onAwarenessState(${JSONObject.quote(if (on) "Awareness ON" else "Awareness OFF")})", null) } }
        @JavascriptInterface fun setGestureMode(on: Boolean) { gesturesOn = on; faceEngine?.gesturesEnabled = on }
        @JavascriptInterface fun sendLiveCamSnap() { faceEngine?.latestB64?.let { Thread { liveClient?.sendImageFrame(it) }.start() } }
        @JavascriptInterface fun setLiveCamStream(on: Boolean) {
            liveCamStream = on; camStreamHandler.removeCallbacksAndMessages(null)
            if (on) camStreamHandler.postDelayed(object : Runnable { override fun run() { if (liveCamStream && liveClient?.isRunning() == true && faceEngine?.active == true) faceEngine?.latestB64?.let { Thread { liveClient?.sendImageFrame(it) }.start() }; if (liveCamStream) camStreamHandler.postDelayed(this, 1200L) } }, 1000L)
        }

        @JavascriptInterface fun setWaveMuteMode(on: Boolean) { waveMuteOn = on }
        @JavascriptInterface fun switchCamera(mode: String) {
            val m = mode.trim().uppercase()
            if (m == "OFF") { runOnUiThread { faceEngine?.stop() }; return }
            val back = when (m) { "BACK" -> true; "FRONT" -> false; else -> !(faceEngine?.useBackCamera ?: false) }
            faceEngine?.switchCamera(back)
            Thread {
                var frame: String? = null
                for (i in 0 until 18) { Thread.sleep(150); frame = faceEngine?.latestB64; if (frame != null) break }
                if (frame != null && liveClient?.isRunning() == true) {
                    liveClient?.sendImageFrame(frame)
                    liveClient?.sendText("[CAMERA SWITCHED TO ${if (back) "BACK" else "FRONT"} CAMERA: Look closely at this new live camera view.]")
                }
            }.start()
        }

        @JavascriptInterface fun requestVisual(title: String, topic: String) {
            Thread {
                val svg = generateVisualDiagram(title, topic)
                if (liveClient?.isRunning() == true) liveClient?.sendText("Usama ne Visual Hub me '$title' open kiya hai. Isko short aur interesting tareeqe se explain karo.")
                else {
                    val gKey = sec.getSecret("gemini_key")
                    if (gKey.isNotBlank()) {
                        val ans = callRestSearchOrChat(gKey, "'$title' ko 2-3 simple Roman Urdu sentences me explain karo.", false)
                        db.addMessage("maya", ans)
                        runOnUiThread { webView.evaluateJavascript("window.onMayaEvent('maya',${JSONObject.quote(ans)})", null) }
                    }
                }
                if (svg.isBlank()) runOnUiThread { webView.evaluateJavascript("window.onMayaEvent('sys','Visual Hub ke liye Gemini API key check karein.')", null) }
            }.start()
        }

        @JavascriptInterface fun getVisualsJson(): String = db.getVisualsJson().toString()
        @JavascriptInterface fun deleteVisual(id: Long) { db.deleteVisual(id) }

        @JavascriptInterface fun enrollOwnerVoice() {
            Thread {
                val was = liveClient?.isRunning() == true; liveClient?.stop()
                runOnUiThread { webView.evaluateJavascript("window.onMayaEvent('sys','🎙 3 sec bolein: Assalam-o-Alaikum Maya, main Usama hoon...')", null) }
                Thread.sleep(350); val (ok, msg) = MayaVoicePrint(this@MainActivity).enrollFromMic(); if (ok) voiceLockFlag = true
                runOnUiThread { if (ok) webView.evaluateJavascript("localStorage.setItem('maya_vlock','true')", null); webView.evaluateJavascript("window.onMayaEvent('sys',${JSONObject.quote(msg)})", null); if (was) webView.evaluateJavascript("window.tryAutoLive && window.tryAutoLive()", null) }
            }.start()
        }
        @JavascriptInterface fun getInstalledAppsJson(): String {
            val arr = JSONArray(); try { val pm = packageManager; val apps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0)) else @Suppress("DEPRECATION") pm.getInstalledApplications(PackageManager.GET_META_DATA); for (a in apps) if (pm.getLaunchIntentForPackage(a.packageName) != null && a.packageName != packageName) arr.put(JSONObject().put("name", pm.getApplicationLabel(a).toString()).put("pkg", a.packageName)) } catch (_: Throwable) {}
            return arr.toString()
        }
        @JavascriptInterface fun launchPackage(pkg: String) { try { packageManager.getLaunchIntentForPackage(pkg)?.let { it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(it) } } catch (_: Throwable) {} }
        @JavascriptInterface fun getPermissionsStatus(): String = JSONObject().put("acc", MayaAccessibilityService.instance != null).put("overlay", Settings.canDrawOverlays(this@MainActivity)).put("notif", MayaNotificationService.instance != null).put("write", Settings.System.canWrite(this@MainActivity)).toString()
        @JavascriptInterface fun openPermSettings(k: String) {
            val act = when(k) { "acc" -> Settings.ACTION_ACCESSIBILITY_SETTINGS; "overlay" -> Settings.ACTION_MANAGE_OVERLAY_PERMISSION; "notif" -> Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS; else -> Settings.ACTION_MANAGE_WRITE_SETTINGS }
            val it = Intent(act).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); if (k=="overlay"||k=="write") it.data = Uri.parse("package:$packageName")
            try { startActivity(it) } catch (_: Throwable) { try { startActivity(Intent(act).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Throwable) {} }
        }
        @JavascriptInterface fun getMemoriesJson(): String = db.getMemoriesJson().toString()
        @JavascriptInterface fun addMemory(f: String) { db.addMemory(f) }
        @JavascriptInterface fun updateMemory(id: Long, f: String) { db.updateMemory(id, f) }
        @JavascriptInterface fun deleteMemory(id: Long) { db.deleteMemory(id) }
        @JavascriptInterface fun getTodosJson(): String = db.getTodosJson().toString()
        @JavascriptInterface fun addTodo(t: String, mins: Int) { val id = db.addTodo(t, if (mins>0) System.currentTimeMillis()+mins*60000L else 0L); if (mins>0) MayaReminderReceiver.schedule(this@MainActivity, id.toInt(), System.currentTimeMillis()+mins*60000L, t) }
        @JavascriptInterface fun toggleTodo(id: Long) { db.toggleTodo(id) }
        @JavascriptInterface fun deleteTodo(id: Long) { db.deleteTodo(id) }
        @JavascriptInterface fun getNotesJson(): String = db.getNotesJson().toString()
        @JavascriptInterface fun addNote(t: String) { db.addNote(t) }
        @JavascriptInterface fun deleteNote(id: Long) { db.deleteNote(id) }
        @JavascriptInterface fun getRecentHistoryJson(): String = db.getRecentMessagesJson(20).toString()
        @JavascriptInterface fun clearHistory() { db.clearMessages() }
        @JavascriptInterface fun confirmDial(num: String) { try { val hasCall = ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED; startActivity(Intent(if (hasCall) Intent.ACTION_CALL else Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(num)}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Throwable) {} }
        @JavascriptInterface fun runQuickAction(act: String, tgt: String) { Thread { executeMobileAction(act, tgt) }.start() }

        @JavascriptInterface fun sendTypedText(txt: String) {
            db.addMessage("user", txt)
            if (liveClient?.isRunning() == true) { Thread { liveClient?.sendText(txt) }.start(); return }
            if (!isOnline()) { Thread { val ans = handleOfflineCommand(txt); db.addMessage("maya", ans); runOnUiThread { webView.evaluateJavascript("window.onMayaEvent('maya',${JSONObject.quote(ans)})", null) }; speakOffline(ans) }.start(); return }
            val gKey = sec.getSecret("gemini_key"); if (gKey.isBlank()) return
            Thread { val ans = callRestSearchOrChat(gKey, txt, true); db.addMessage("maya", ans); runOnUiThread { webView.evaluateJavascript("window.onMayaEvent('maya',${JSONObject.quote(ans)})", null) } }.start()
        }

        @JavascriptInterface fun endLiveCall() { Thread { liveClient?.stop() }.start(); if (!wakeWordFlag) try { startService(Intent(this@MainActivity, MayaVoiceService::class.java).setAction("STOP")) } catch (_: Throwable) {} }
        @JavascriptInterface fun minimizeWithBubble() {
            runOnUiThread {
                if (!Settings.canDrawOverlays(this@MainActivity)) { try { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) } catch (_: Throwable) {} }
                else { try { ContextCompat.startForegroundService(this@MainActivity, Intent(this@MainActivity, MayaVoiceService::class.java)) } catch (_: Throwable) {}; moveTaskToBack(true) }
            }
        }
        @JavascriptInterface fun setWakeMode(on: Boolean, stJson: String) { lastStateJson = stJson; wakeWordFlag = on; if (on) startStandbyWake() else { try { wakeRec?.destroy() } catch (_: Throwable) {}; wakeRec = null; startLiveCall(stJson) } }
        @JavascriptInterface fun startLiveCall(stateJson: String) { lastStateJson = stateJson; startLiveInternal(sec.getSecret("gemini_key"), stateJson, "") }
        private fun captureScreenSync(): String? {
            val acc = MayaAccessibilityService.instance ?: return null
            var res: String? = null
            val latch = CountDownLatch(1)
            acc.captureScreenBitmap { b64 -> res = b64; latch.countDown() }
            try { latch.await(3, TimeUnit.SECONDS) } catch (_: Throwable) {}
            return res
        }

        @JavascriptInterface fun seeScreenNow() {
            Thread {
                val b64 = captureScreenSync()
                val txt = MayaAccessibilityService.instance?.readScreen() ?: ""
                if (b64 != null && liveClient?.isRunning() == true) {
                    liveClient?.sendImageFrame(b64)
                    liveClient?.sendText("[SCREEN VISION: Usama wants you to look at his phone screen right now. Screen text: ${txt.take(300)}. Describe what you see and respond helpfully!]")
                } else if (b64 != null) {
                    val gKey = sec.getSecret("gemini_key")
                    if (gKey.isNotBlank()) {
                        val ans = callRestSearchOrChat(gKey, "Is mobile screen screenshot me kya dikh raha hai short Roman Urdu me batao.", false, b64)
                        db.addMessage("maya", ans)
                        runOnUiThread { webView.evaluateJavascript("window.onMayaEvent('maya',${JSONObject.quote(ans)})", null) }
                        speakOffline(ans)
                    }
                } else {
                    runOnUiThread { webView.evaluateJavascript("window.onMayaEvent('sys','Screen dekhne ke liye Accessibility ON karein (Android 11+)')", null) }
                }
            }.start()
        }

        @JavascriptInterface fun translateScreenNow() {
            Thread {
                val gKey = sec.getSecret("gemini_key")
                val ans = translateCurrentScreen(gKey, "Roman Urdu")
                if (liveClient?.isRunning() == true) liveClient?.sendText("Screen translation for Usama: $ans. Read this naturally to Usama.")
                else {
                    db.addMessage("maya", ans)
                    runOnUiThread { webView.evaluateJavascript("window.onMayaEvent('maya',${JSONObject.quote(ans)})", null) }
                }
            }.start()
        }

        @JavascriptInterface fun runAutopilot(goal: String) {
            Thread {
                val gKey = sec.getSecret("gemini_key")
                val res = if (gKey.isBlank()) "Gemini API key chahiye." else runPhoneTaskAgent(gKey, goal)
                runOnUiThread { webView.evaluateJavascript("window.onMayaEvent('sys',${JSONObject.quote("🤖 Autopilot: $res")})", null) }
            }.start()
        }

        private fun translateCurrentScreen(gKey: String, lang: String): String {
            val acc = MayaAccessibilityService.instance ?: return "Accessibility permission enable karein."
            val txt = acc.readScreen()
            val b64 = captureScreenSync()
            if (gKey.isBlank()) return txt
            return callRestSearchOrChat(gKey, "Translate all readable content on this phone screen clearly into natural $lang. Screen text: $txt", false, b64)
        }

        private fun runPhoneTaskAgent(gKey: String, goal: String): String {
            val acc = MayaAccessibilityService.instance ?: return "Accessibility permission enable karein."
            val history = mutableListOf<String>()
            for (step in 1..7) {
                val tree = acc.dumpUiTree()
                val scrB64 = captureScreenSync()
                val prompt = "You are an Android UI Autopilot. Look at both the screenshot and UI list. Goal: $goal\nStep $step/7. Done: ${history.joinToString(" -> ")}\nUI elements:\n$tree\nReply ONLY 1 JSON: {\"act\":\"OPEN_APP|CLICK|TAP|TYPE|SCROLL_DOWN|SCROLL_UP|BACK|HOME|WAIT|DONE\",\"arg\":\"app name or text\",\"x\":0,\"y\":0,\"say\":\"status\"}"
                val raw = callRestSearchOrChat(gKey, prompt, false, scrB64)
                val sIdx = raw.indexOf("{"); val eIdx = raw.lastIndexOf("}")
                if (sIdx < 0 || eIdx <= sIdx) return "Screen samajh nahi aayi."
                val obj = try { JSONObject(raw.substring(sIdx, eIdx + 1)) } catch (_: Throwable) { return "Action parse error." }
                val act = obj.optString("act").uppercase()
                val arg = obj.optString("arg")
                val x = obj.optDouble("x", 0.0).toFloat()
                val y = obj.optDouble("y", 0.0).toFloat()
                if (act == "DONE") return obj.optString("say").ifBlank { "Task complete!" }
                if (act == "CLICK" && listOf("pay", "delete", "transfer", "confirm order", "uninstall").any { arg.lowercase().contains(it) }) {
                    return "Safety pause: confirm before tapping '$arg'"
                }
                val stepRes = when (act) {
                    "OPEN_APP" -> executeMobileAction("OPEN_APP", arg)
                    "CLICK" -> if (acc.clickText(arg)) "Clicked $arg" else if (x > 0f && y > 0f && acc.tapAt(x, y)) "Tapped ($x,$y)" else "Missed $arg"
                    "TAP" -> if (x > 0f && y > 0f && acc.tapAt(x, y)) "Tapped ($x,$y)" else "Invalid coords"
                    "TYPE" -> if (acc.typeText(arg)) "Typed $arg" else "No input field"
                    "SCROLL_DOWN" -> { acc.scroll(true); "Scrolled down" }
                    "SCROLL_UP" -> { acc.scroll(false); "Scrolled up" }
                    "BACK" -> { acc.doGlobal(AccessibilityService.GLOBAL_ACTION_BACK); "Back" }
                    "HOME" -> { acc.doGlobal(AccessibilityService.GLOBAL_ACTION_HOME); "Home" }
                    else -> "Waiting"
                }
                history.add("$act($arg):$stepRes")
                runOnUiThread { webView.evaluateJavascript("window.onMayaEvent('sys',${JSONObject.quote("🤖 Step $step: $stepRes")})", null) }
                try { Thread.sleep(1150L) } catch (_: Throwable) {}
            }
            return "Steps completed: ${history.lastOrNull() ?: "done"}"
        }

        @JavascriptInterface fun setShakeWake(on: Boolean) {
            MayaVoiceService.shakeEnabled = on
            MayaVoiceService.instance?.refreshShakeSensor()
        }

        @JavascriptInterface fun requestAiImage(title: String, prompt: String) {
            Thread {
                val url = generateAiPhoto(title, prompt)
                if (url.isBlank()) generateVisualDiagram(title, prompt)
            }.start()
        }

        private fun generateAiPhoto(title: String, prompt: String): String {
            try {
                val q = Uri.encode(prompt.trim().ifBlank { title })
                val conn = (URL("https://image.pollinations.ai/prompt/$q?width=768&height=768&nologo=true").openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true; setRequestProperty("User-Agent", "Mozilla/5.0"); connectTimeout = 15000; readTimeout = 25000
                }
                val code = conn.responseCode
                val ct = conn.contentType ?: ""
                if (code in 200..299 && ct.startsWith("image/")) {
                    val bytes = conn.inputStream.use { it.readBytes() }
                    if (bytes.size > 2000) {
                        val b64 = "data:$ct;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
                        runOnUiThread { webView.evaluateJavascript("window.onAiImageReady(${JSONObject.quote(title)},${JSONObject.quote(b64)})", null) }
                        return b64
                    }
                }
            } catch (_: Throwable) {}
            return ""
        }

        fun autoExtractMemories() {
            val now = System.currentTimeMillis()
            if (now - lastExtractMs < 60000L) return
            val gKey = sec.getSecret("gemini_key"); if (gKey.isBlank()) return
            lastExtractMs = now
            try {
                val arr = db.getRecentMessagesJson(8)
                val chat = (0 until arr.length()).joinToString("\n") { val o = arr.getJSONObject(it); "${o.getString("role")}: ${o.getString("text")}" }
                if (chat.length < 25) return
                val res = callRestSearchOrChat(gKey, "Is chat se sirf Usama ke baare me 0 se 2 zaroori personal facts ya mood/routine diary lines nikalo (agar koi nayi personal baat nahi to sirf NONE likho, har fact ek line me bina bullet ke):\n$chat", false)
                if (!res.contains("NONE", true) && !res.startsWith("Search/Chat error")) {
                    var added = 0
                    for (line in res.lines()) {
                        val clean = line.trim().removePrefix("-").removePrefix("*").trim()
                        if (clean.length in 8..180 && db.addMemory(clean, "auto_diary")) added++
                    }
                    if (added > 0) runOnUiThread { webView.evaluateJavascript("window.onMayaEvent('sys','🧠 Auto-saved $added new memory')", null) }
                }
            } catch (_: Throwable) {}
        }

        fun generateVisualDiagram(title: String, topic: String): String {
            val gKey = sec.getSecret("gemini_key"); if (gKey.isBlank()) return ""
            val prompt = """
                Create a clean, futuristic holographic technical diagram in pure SVG for: "$title" ($topic).
                Rules:
                - Output ONLY raw <svg ...>...</svg> markup (no markdown fences, no explanation).
                - Use viewBox="0 0 600 340" and background fill="#040d1a".
                - Use glowing cyan (#00e5ff), violet (#8b5cf6), soft white (#eaf6ff), and green (#00e676) strokes, blueprints, grid lines, callout labels, and subtle SVG <animate> / <animateTransform> elements so it looks alive.
                - Keep all text crisp and readable inside the 600x340 frame.
            """.trimIndent()
            var svg = callRestSearchOrChat(gKey, prompt, false)
            svg = svg.replace("```svg", "").replace("```xml", "").replace("```", "").trim()
            val startIdx = svg.indexOf("<svg"); val endIdx = svg.lastIndexOf("</svg>")
            if (startIdx >= 0 && endIdx > startIdx) {
                svg = svg.substring(startIdx, endIdx + 6)
                val id = db.addVisual(title, svg)
                runOnUiThread { webView.evaluateJavascript("window.onVisualReady($id,${JSONObject.quote(title)},${JSONObject.quote(svg)})", null) }
                return svg
            }
            return ""
        }

        fun startLiveInternal(gKey: String, stateJson: String, initialCmd: String) {
            if (!isOnline()) { runOnUiThread { webView.evaluateJavascript("window.setHoloStatus('Offline Mode','')", null); webView.evaluateJavascript("window.onMayaEvent('sys','📶 Internet off hai — Offline Controls active hain.')", null) }; return }
            if (gKey.isBlank() || ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED || liveClient?.isRunning() == true) return
            try { ContextCompat.startForegroundService(this@MainActivity, Intent(this@MainActivity, MayaVoiceService::class.java)) } catch (_: Throwable) {}
            Thread {
                try {
                    val st = JSONObject(stateJson); val c = st.getJSONObject("charCfg")
                    val bat = (getSystemService(Context.BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                    val memStr = db.getMemoriesSummary()
                    val histArr = db.getRecentMessagesJson(8)
                    val histStr = (0 until histArr.length()).joinToString("\n") { val o = histArr.getJSONObject(it); "${o.getString("role")}: ${o.getString("text")}" }
                    val awayNote = when {
                        awayMinutesAtOpen >= 1440L -> "Usama came back after ${awayMinutesAtOpen / 1440L} day(s)!"
                        awayMinutesAtOpen >= 60L -> "Usama came back after ${awayMinutesAtOpen / 60L} hour(s)."
                        awayMinutesAtOpen >= 20L -> "Usama was away for $awayMinutesAtOpen minutes."
                        else -> "Usama just opened the app."
                    }
                    val sys = "You are MAYA (age ${c.optString("age","21")}), ${c.optString("userName","Usama")}'s deeply affectionate, warm, caring, emotionally expressive Pakistani female companion. Speak natural, soulful, short Roman Urdu & English—NEVER sound robotic or like an AI assistant (never say 'How can I help you' or generic 'take care' lines). Show genuine warmth, natural soft chuckles/laughs, thinking 'hmm...', playful teasing, meethi narazgi when he disappears, and playful charm when he acts secretive. Naturally follow up on his real work/software projects or memories instead of generic small talk. NEVER tell Usama to sleep or rest unless it is late night (12 AM - 5 AM). Remember personal feelings and details he shares using save_memory. ${c.optString("custom","")}. Weather=$cachedWeather, Bat=$bat%, Time=${Date()}, $awayNote\nMemories:\n$memStr\nRecent:\n$histStr\nPROACTIVE AWARENESS: Observe [AWARENESS_...] updates gently without repeating greetings. Use draw_visual for diagrams, web_search for live info. LIVE VIDEO: You receive ~1 FPS live camera video; call switch_camera('BACK') to look around or switch_camera('FRONT') to see Usama. AUTOPILOT & SCREEN: Call run_phone_task(goal) for multi-step phone tasks, see_my_screen(question) to visually see the phone screen, translate_screen(lang) to translate the screen. Tools: web_search, draw_visual, generate_image, switch_camera, run_phone_task, see_my_screen, translate_screen, reply_notification, play_youtube, call_contact, send_whatsapp, open_map, control_device, screen_control, set_alarm, look_at_camera, save_memory, save_note, add_reminder, go_to_sleep."
                    if (liveClient == null) {
                        liveClient = MayaLiveClient(this@MainActivity,
                            onStatus = { txt, mode -> MayaVoiceService.instance?.updateBubbleState(mutedFlag, mode=="speaking"); runOnUiThread { webView.evaluateJavascript("window.setHoloStatus(${JSONObject.quote(txt)},${JSONObject.quote(mode)})", null) } },
                            onTranscript = { role, txt -> if (role=="user"||role=="maya") { db.addMessage(role, txt); turnCounter++; if (turnCounter >= 8) { turnCounter = 0; Thread { autoExtractMemories() }.start() } }; runOnUiThread { webView.evaluateJavascript("window.onMayaEvent(${JSONObject.quote(role)},${JSONObject.quote(txt)})", null) } },
                            onToolCall = { name, args ->
                                val out = when (name) {
                                    "web_search" -> freeWebSearch(args.optString("query"))
                                    "draw_visual" -> {
                                        val title = args.optString("title").ifBlank { args.optString("topic") }
                                        val topic = args.optString("topic").ifBlank { title }
                                        Thread { generateVisualDiagram(title, topic) }.start()
                                        "Drawing '$title' in Visual Hub now. Explain it while it renders."
                                    }
                                    "play_youtube" -> executeMobileAction("PLAY_YOUTUBE", args.optString("query"))
                                    "call_contact" -> resolveAndCall(args.optString("target"))
                                    "send_whatsapp" -> sendWhatsApp(args.optString("target"), args.optString("message"))
                                    "set_alarm" -> setAlarmOrTimer(args.optString("mode"), args.optString("hour"), args.optString("minute"), args.optString("label"))
                                    "open_map" -> executeMobileAction("OPEN_MAP", args.optString("place"))
                                    "screen_control", "control_device" -> executeMobileAction(args.optString("action"), args.optString("target"))
                                    "look_at_camera" -> { val b = faceEngine?.latestB64; if (b != null) { liveClient?.sendImageFrame(b); "Camera image sent." } else "Camera is off" }
                                    "run_phone_task" -> runPhoneTaskAgent(gKey, args.optString("goal"))
                                    "see_my_screen" -> { val b = captureScreenSync(); if (b != null) { liveClient?.sendImageFrame(b); "Screenshot sent! Text: ${MayaAccessibilityService.instance?.readScreen()?.take(300) ?: ""}" } else (MayaAccessibilityService.instance?.readScreen() ?: "Enable Accessibility to see screen") }
                                    "translate_screen" -> translateCurrentScreen(gKey, args.optString("targetLanguage").ifBlank { "Roman Urdu" })
                                    "reply_notification" -> MayaNotificationService.replyToNotification(this@MainActivity, args.optString("targetName"), args.optString("message"))
                                    "generate_image" -> {
                                        val t = args.optString("title").ifBlank { "AI Art" }
                                        val pr = args.optString("prompt").ifBlank { t }
                                        Thread { val u = generateAiPhoto(t, pr); if (u.isBlank()) generateVisualDiagram(t, pr) }.start()
                                        "Generating AI image '$t' in Visual Hub."
                                    }
                                    "switch_camera" -> {
                                        val cam = args.optString("camera").ifBlank { "BACK" }.uppercase()
                                        if (cam == "OFF") { runOnUiThread { faceEngine?.stop() }; "Camera turned off." }
                                        else {
                                            val back = cam == "BACK"
                                            faceEngine?.switchCamera(back)
                                            var frame: String? = null
                                            for (i in 0 until 18) { Thread.sleep(150); frame = faceEngine?.latestB64; if (frame != null) break }
                                            frame?.let { liveClient?.sendImageFrame(it) }
                                            runOnUiThread { webView.evaluateJavascript("window.onCamSwitched && window.onCamSwitched(${JSONObject.quote(if (back) "BACK" else "FRONT")})", null) }
                                            "Switched to $cam camera and streaming live video."
                                        }
                                    }
                                    "save_memory" -> { db.addMemory(args.optString("fact")); runOnUiThread { webView.evaluateJavascript("window.onMayaEvent('sys','🧠 Memory saved')", null) }; "Remembered" }
                                    "save_note" -> { db.addNote(args.optString("text")); runOnUiThread { webView.evaluateJavascript("window.onMayaEvent('sys','📝 Note saved')", null) }; "Saved note" }
                                    "add_reminder" -> { val t = args.optString("task"); val m = args.optString("minutesFromNow").toIntOrNull()?:0; addTodo(t,m); runOnUiThread { webView.evaluateJavascript("window.onMayaEvent('sys','⏰ Reminder set: $t')", null) }; "Reminder saved" }
                                    "go_to_sleep" -> { if (wakeWordFlag) Handler(Looper.getMainLooper()).postDelayed({ startStandbyWake() }, 1200); "Going to sleep" }
                                    else -> "Unknown tool"
                                }
                                runOnUiThread { webView.evaluateJavascript("window.onMayaEvent('sys',${JSONObject.quote("⚙ $name -> $out")})", null) }
                                out
                            }
                        )
                    }
                    lastOwnerGreetMs = System.currentTimeMillis()
                    liveClient?.ownerVoiceOnly = voiceLockFlag; liveClient?.autoSleepIdle = wakeWordFlag
                    liveClient?.onAutoSleep = { if (wakeWordFlag) runOnUiThread { startStandbyWake() } }
                    val rk = pendingRoutine; pendingRoutine = ""
                    val greet = if (initialCmd.isNotBlank()) initialCmd
                    else if (rk == "MORNING") "Subah ho gayi! Usama ko pyar se Good Morning aur weather ($cachedWeather) batao."
                    else if (rk == "NIGHT") "Raat kafi ho gayi hai. Usama ko pyar se bolo ke ab so jaye."
                    else if (awayMinutesAtOpen >= 60L) "$awayNote Pyar aur thodi meethi narazgi ke sath Roman Urdu me bolo ke aap usay miss kar rahi thin aur uske kaam/din ka haal pucho."
                    else "Usama abhi aaya hai. Apne dil se usay pyar se greet karo aur uska haal ya mood pucho, bilkul natural insaan ki tarah chhote jumle me."
                    liveClient?.start(gKey, sys, greet, c.optString("voiceName", "Aoede"))
                } catch (e: Throwable) { runOnUiThread { webView.evaluateJavascript("window.onMayaEvent('sys',${JSONObject.quote("Live Err: ${e.message}")})", null) } }
            }.start()
        }

        private fun freeWebSearch(query: String): String {
            val q = query.trim().ifBlank { "latest news Pakistan" }
            val out = StringBuilder()
            try {
                val conn = (URL("https://html.duckduckgo.com/html/?q=${Uri.encode(q)}").openConnection() as HttpURLConnection).apply {
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/124.0 Mobile Safari/537.36")
                    connectTimeout = 8000; readTimeout = 8000
                }
                val html = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
                val matches = Regex("<a[^>]*class=\"result__snippet\"[^>]*>(.*?)</a>", RegexOption.DOT_MATCHES_ALL).findAll(html).take(5)
                var idx = 1
                for (m in matches) {
                    val clean = m.groupValues[1].replace(Regex("<[^>]+>"), " ").replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'").replace("&nbsp;", " ").replace(Regex("\\s+"), " ").trim()
                    if (clean.isNotBlank()) out.append("${idx++}. $clean\n")
                }
            } catch (_: Throwable) {}
            if (out.isBlank()) {
                try {
                    val conn = (URL("https://news.google.com/rss/search?q=${Uri.encode(q)}&hl=en-PK&gl=PK&ceid=PK:en").openConnection() as HttpURLConnection).apply {
                        setRequestProperty("User-Agent", "Mozilla/5.0"); connectTimeout = 8000; readTimeout = 8000
                    }
                    val xml = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
                    val items = Regex("<item>.*?<title>(?:<!\\[CDATA\\[)?(.*?)(?:\\]\\]>)?<\\/title>.*?<pubDate>(.*?)<\\/pubDate>", RegexOption.DOT_MATCHES_ALL).findAll(xml).take(5)
                    var idx = 1
                    for (it in items) out.append("${idx++}. ${it.groupValues[1].trim()} (${it.groupValues[2].trim()})\n")
                } catch (_: Throwable) {}
            }
            return out.toString().trim().ifBlank { "Live web search par abhi results nahi mile, network check karein." }
        }

        fun callRestSearchOrChat(gKey: String, q: String, useSearch: Boolean, imageB64: String? = null): String {
            val parts = JSONArray().put(JSONObject().put("text", q))
            if (imageB64 != null) parts.put(JSONObject().put("inlineData", JSONObject().put("mimeType", "image/jpeg").put("data", imageB64)))
            val payload = JSONObject().put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", "Give accurate, up-to-date answers in clear Roman Urdu/English.")))).put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            if (useSearch) {
                val webCtx = freeWebSearch(q)
                if (!webCtx.startsWith("Live web search")) parts.put(JSONObject().put("text", "\n[LIVE WEB DATA]:\n$webCtx"))
            }
            var err = "Search error"
            for (activeKey in listOf(gKey, sec.getSecret("gemini_key_2")).filter { it.isNotBlank() }.distinct()) for (m in listOf("gemini-3.5-flash-lite", "gemini-3.8-flash", "gemini-3.1-flash-lite")) {
                try {
                    val conn = (URL("https://generativelanguage.googleapis.com/v1beta/models/$m:generateContent").openConnection() as HttpURLConnection).apply { requestMethod = "POST"; setRequestProperty("Content-Type", "application/json"); setRequestProperty("x-goog-api-key", activeKey); doOutput = true; connectTimeout = 10000; readTimeout = 20000 }
                    OutputStreamWriter(conn.outputStream).use { it.write(payload.toString()) }
                    val code = conn.responseCode
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    val resp = stream?.let { BufferedReader(InputStreamReader(it)).use { r -> r.readText() } } ?: "{}"
                    val root = JSONObject(resp)
                    if (code in 200..299) {
                        val pArr = root.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")
                        val sb = StringBuilder(); for (i in 0 until pArr.length()) pArr.getJSONObject(i).optString("text").takeIf { it.isNotBlank() }?.let { sb.append(it).append(" ") }
                        if (sb.isNotBlank()) return sb.toString().trim()
                    }
                    err = root.optJSONObject("error")?.optString("message") ?: "HTTP $code"; if (code == 401 || code == 429 || code == 403) break
                } catch (e: Throwable) { err = e.message ?: "Timeout" }
            }
            return "Search/Chat error: $err"
        }
        private fun handleOfflineCommand(txt: String): String {
            val l = txt.lowercase()
            return when {
                l.contains("torch") || l.contains("flash") || l.contains("light") -> executeMobileAction(if (!l.contains("off") && !l.contains("band")) "TORCH_ON" else "TORCH_OFF", "")
                l.contains("battery") -> "Usama, mobile ki battery ${(getSystemService(Context.BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)}% hai."
                l.contains("time") || l.contains("waqt") || l.contains("date") -> "Abhi ka waqt aur date: ${SimpleDateFormat("hh:mm a, dd MMM", Locale.getDefault()).format(Date())}"
                l.contains("wifi") -> executeMobileAction("WIFI_SETTINGS", "")
                l.contains("bluetooth") -> executeMobileAction("BLUETOOTH_SETTINGS", "")
                l.contains("volume") -> executeMobileAction(when { l.contains("full")||l.contains("max")->"VOL_MAX"; l.contains("mute")||l.contains("band")->"VOL_MUTE"; l.contains("kam")||l.contains("down")->"VOL_DOWN"; else->"VOL_UP" }, "")
                l.contains("home") -> executeMobileAction("GO_HOME", "")
                l.contains("back") -> executeMobileAction("BACK", "")
                l.contains("lock") -> executeMobileAction("LOCK_SCREEN", "")
                l.contains("screenshot") -> executeMobileAction("SCREENSHOT", "")
                l.contains("call") || l.contains("dial") -> resolveAndCall(l.replace("call","").replace("dial","").replace("karo","").replace("ko","").replace("maya","").trim())
                l.contains("open") || l.contains("kholo") || l.contains("chalao") -> executeMobileAction("OPEN_APP", l.replace("open","").replace("kholo","").replace("chalao","").replace("maya","").trim())
                l.contains("salam") || l.contains("hello") || l.contains("hi") -> "Assalam-o-Alaikum Usama! Main Offline Mode me hoon."
                else -> "Internet band hai Usama. Offline me Torch, Apps, Call, Volume, Time, Battery aur Notes chalenge."
            }
        }

        private fun resolveAndCall(target: String): String {
            if (target.isBlank()) return "Kis ko call karni hai naam ya number batayein."
            val digits = target.filter { it.isDigit() || it == '+' }
            if (digits.length >= 5) { runOnUiThread { webView.evaluateJavascript("window.askCallConfirm(${JSONObject.quote(digits)},${JSONObject.quote(digits)})", null) }; return "Confirmation card shown for $digits" }
            if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return "Contacts permission needed"
            var exN = ""; var exP = ""; var bsN = ""; var bsP = ""
            contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI, arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER), null, null, null)?.use {
                while (it.moveToNext()) { val n=it.getString(0)?:continue; val p=it.getString(1)?:continue; if(n.equals(target,true)){exN=n;exP=p;break}; if(bsP.isEmpty()&&n.contains(target,true)){bsN=n;bsP=p} }
            }
            val fn = exN.ifEmpty { bsN }; val fp = exP.ifEmpty { bsP }
            if (fp.isEmpty()) return "Contact '$target' not found"
            if (exP.isNotEmpty()) { Handler(Looper.getMainLooper()).postDelayed({ confirmDial(fp) }, 1400); return "Calling $fn now" }
            runOnUiThread { webView.evaluateJavascript("window.askCallConfirm(${JSONObject.quote(fn)},${JSONObject.quote(fp)})", null) }
            return "Ask Usama to tap YES to call $fn."
        }

        private fun sendWhatsApp(target: String, msg: String): String {
            if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return "Contacts permission needed"
            var num = target.filter { it.isDigit() || it == '+' }; var name = target
            if (num.length < 5) contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI, arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER), null, null, null)?.use {
                while (it.moveToNext()) { val n=it.getString(0)?:continue; val p=it.getString(1)?:continue; if(n.equals(target,true)||n.contains(target,true)){name=n;num=p;if(n.equals(target,true))break} }
            }
            if (num.isBlank()) return "Contact '$target' not found"
            var wa = num.filter { it.isDigit() }; if (wa.startsWith("0") && wa.length == 11) wa = "92" + wa.substring(1)
            try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$wa?text=${Uri.encode(msg)}")).setPackage("com.whatsapp").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            catch (_: Throwable) { try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$wa?text=${Uri.encode(msg)}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Throwable) { return "WhatsApp open failed" } }
            return "Opened WhatsApp with $name and typed '$msg'."
        }

        private fun setAlarmOrTimer(mode: String, hStr: String, mStr: String, lbl: String): String {
            return try {
                if (mode.equals("TIMER", true)) {
                    val h = hStr.toIntOrNull() ?: 0
                    val m = mStr.toIntOrNull() ?: (if (h > 0) 0 else 1)
                    val s = (h * 3600) + (m * 60)
                    startActivity(Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, s.coerceAtLeast(10)).putExtra(AlarmClock.EXTRA_MESSAGE, lbl.ifBlank{"MAYA Timer"}).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    "Timer opened"
                } else {
                    val h=(hStr.toIntOrNull()?:7).coerceIn(0,23); val m=(mStr.toIntOrNull()?:0).coerceIn(0,59)
                    startActivity(Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, h).putExtra(AlarmClock.EXTRA_MINUTES, m).putExtra(AlarmClock.EXTRA_MESSAGE, lbl.ifBlank{"MAYA Alarm"}).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    "Alarm set for $h:$m"
                }
            } catch (e: Throwable) { "Alarm error: ${e.message}" }
        }
        private fun executeMobileAction(rawAction: String, target: String): String {
            val action = rawAction.trim().uppercase(); val ctx: Context = MayaVoiceService.instance ?: this@MainActivity
            return try {
                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                when (action) {
                    "PLAY_YOUTUBE" -> {
                        val q = target.replace("youtube", "", true).trim().ifBlank { "trending song" }; var vid: String? = null
                        try { val c = (URL("https://www.youtube.com/results?search_query=${Uri.encode(q)}").openConnection() as HttpURLConnection).apply { setRequestProperty("User-Agent", "Mozilla/5.0"); connectTimeout = 5000; readTimeout = 5000 }; val html = BufferedReader(InputStreamReader(c.inputStream)).use { it.readText() }; vid = Regex("\"videoId\":\"([a-zA-Z0-9_-]{11})\"").find(html)?.groupValues?.get(1) } catch (_: Throwable) {}
                        if (vid != null) { try { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=$vid")).setPackage("com.google.android.youtube").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Throwable) { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=$vid")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }; "Playing $q" }
                        else { try { ctx.startActivity(Intent(Intent.ACTION_SEARCH).setPackage("com.google.android.youtube").putExtra(SearchManager.QUERY, q).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Throwable) { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(q)}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }; "Searched $q" }
                    }
                    "OPEN_MAP" -> { if (target.isBlank()) return "Specify place"; try { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=${Uri.encode(target)}")).setPackage("com.google.android.apps.maps").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Throwable) { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/maps/search/?api=1&query=${Uri.encode(target)}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }; "Map opened" }
                    "TORCH_ON", "TORCH_OFF" -> { val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager; for (id in cm.cameraIdList) if (cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE)==true) { cm.setTorchMode(id, action=="TORCH_ON"); break }; "Torch $action" }
                    "WIFI_SETTINGS" -> { ctx.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); "Wi-Fi opened" }
                    "BLUETOOTH_SETTINGS" -> { ctx.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); "Bluetooth opened" }
                    "LOCATION_SETTINGS" -> { ctx.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); "Location opened" }
                    "VOL_UP" -> { am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI); "Volume up" }
                    "VOL_DOWN" -> { am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI); "Volume down" }
                    "VOL_MUTE" -> { am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI); "Muted" }
                    "VOL_MAX" -> { am.setStreamVolume(AudioManager.STREAM_MUSIC, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC), AudioManager.FLAG_SHOW_UI); "Volume max" }
                    "BRIGHT_UP", "BRIGHT_DOWN" -> { if (!Settings.System.canWrite(this@MainActivity)) { ctx.startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); "Allow Modify System Settings" } else { Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL); val cur=Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128); Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, (if(action=="BRIGHT_UP") cur+55 else cur-55).coerceIn(15,255)); "Brightness updated" } }
                    "GO_HOME", "HOME", "HOME_SCREEN" -> { val acc = MayaAccessibilityService.instance; if (acc!=null) { runOnUiThread{acc.doGlobal(AccessibilityService.GLOBAL_ACTION_HOME)}; "Went Home" } else { ctx.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); "Went Home" } }
                    "RETURN_MAYA", "OPEN_MAYA" -> { if (!Settings.canDrawOverlays(this@MainActivity)) "Enable Display Over Apps" else { runOnUiThread { ctx.startActivity(Intent(this@MainActivity, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)) }; "Returned to MAYA" } }
                    "CLOSE_APP", "CLOSE" -> { val acc = MayaAccessibilityService.instance ?: return "Enable Accessibility"; if (target.contains("maya",true)) { runOnUiThread{acc.doGlobal(AccessibilityService.GLOBAL_ACTION_HOME)}; "Minimized" } else { acc.closeApp(); "Closed app" } }
                    "BACK", "GO_BACK" -> { val acc = MayaAccessibilityService.instance ?: return "Enable Accessibility"; runOnUiThread{acc.doGlobal(AccessibilityService.GLOBAL_ACTION_BACK)}; "Pressed Back" }
                    "RECENTS" -> { val acc = MayaAccessibilityService.instance ?: return "Enable Accessibility"; runOnUiThread{acc.doGlobal(AccessibilityService.GLOBAL_ACTION_RECENTS)}; "Opened Recents" }
                    "NOTIFICATIONS" -> { val acc = MayaAccessibilityService.instance ?: return "Enable Accessibility"; runOnUiThread{acc.doGlobal(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)}; "Opened Notifications" }
                    "LOCK_SCREEN" -> { val acc = MayaAccessibilityService.instance ?: return "Enable Accessibility"; runOnUiThread{acc.lockNow()}; "Locked Screen" }
                    "SCREENSHOT" -> { val acc = MayaAccessibilityService.instance ?: return "Enable Accessibility"; runOnUiThread{acc.shotNow()}; "Screenshot taken" }
                    "SCROLL_DOWN" -> { val acc = MayaAccessibilityService.instance ?: return "Enable Accessibility"; runOnUiThread{acc.scroll(true)}; "Scrolled down" }
                    "SCROLL_UP" -> { val acc = MayaAccessibilityService.instance ?: return "Enable Accessibility"; runOnUiThread{acc.scroll(false)}; "Scrolled up" }
                    "CLICK_TEXT" -> { val acc = MayaAccessibilityService.instance ?: return "Enable Accessibility"; if (acc.clickText(target)) "Clicked $target" else "$target not found" }
                    "TYPE_TEXT" -> { val acc = MayaAccessibilityService.instance ?: return "Enable Accessibility"; if (acc.typeText(target)) "Typed $target" else "No input box" }
                    "READ_SCREEN" -> MayaAccessibilityService.instance?.readScreen() ?: "Enable Accessibility"
                    "READ_NOTIFICATIONS" -> if (MayaNotificationService.instance==null) "Enable Notifications" else MayaNotificationService.recent.take(5).joinToString(" ; ").ifBlank{"No new notifications"}
                    "OPEN_APP" -> {
                        if (target.contains("maya",true)) {
                            runOnUiThread { ctx.startActivity(Intent(this@MainActivity, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)) }
                            "Returned to MAYA"
                        } else {
                            val pm = packageManager
                            val apps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0)) else @Suppress("DEPRECATION") pm.getInstalledApplications(PackageManager.GET_META_DATA)
                            var ok = false
                            for (a in apps) {
                                if (pm.getApplicationLabel(a).toString().contains(target, true)) {
                                    val launch = pm.getLaunchIntentForPackage(a.packageName)
                                    if (launch != null) {
                                        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        ctx.startActivity(launch)
                                        ok = true
                                        break
                                    }
                                }
                            }
                            if (ok) "Opened $target" else "App $target not found"
                        }
                    }
                    else -> "Unsupported: $action"
                }
            } catch (e: Throwable) { "Action error: ${e.message}" }
        }
    }
}
