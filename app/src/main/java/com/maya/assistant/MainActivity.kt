package com.maya.assistant

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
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
    @Volatile private var liveCamStream = false
    private val camStreamHandler = Handler(Looper.getMainLooper())

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res[Manifest.permission.CAMERA] == true) faceEngine?.start(this)
        if (res[Manifest.permission.RECORD_AUDIO] == true) runOnUiThread { webView.evaluateJavascript("window.tryAutoLive && window.tryAutoLive()", null) }
    }

    private val imgLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) Thread {
            try {
                val bmp = android.graphics.BitmapFactory.decodeStream(contentResolver.openInputStream(uri)) ?: return@Thread
                val sc = android.graphics.Bitmap.createScaledBitmap(bmp, 300, 300, true)
                val out = ByteArrayOutputStream(); sc.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, out)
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
                val sc = android.graphics.Bitmap.createScaledBitmap(bmp, (bmp.width * r).toInt().coerceAtLeast(1), (bmp.height * r).toInt().coerceAtLeast(1), true)
                val out = ByteArrayOutputStream(); sc.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, out)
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
    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sec = MayaSecureStorage(this); db = MayaDbHelper(this)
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
                if ((st == "OWNER_USAMA" || st == "FACE_UNENROLLED") && now - lastOwnerGreetMs > 120000L && liveClient?.isRunning() == true) {
                    lastOwnerGreetMs = now; if (b64 != null) liveClient?.sendImageFrame(b64)
                    liveClient?.sendText(if (st == "OWNER_USAMA") "[CAMERA: Owner Usama arrived! Greet warmly by name.]" else "[CAMERA: Face detected, greet Usama warmly.]")
                } else if (st == "UNKNOWN_FACE" && now - lastOwnerGreetMs > 120000L && liveClient?.isRunning() == true) {
                    lastOwnerGreetMs = now
                    liveClient?.sendText("[CAMERA: Unrecognized person looking at Usama's phone. Ask politely who they are.]")
                }
            },
            onEnrolled = { _, msg -> runOnUiThread { webView.evaluateJavascript("window.onMayaEvent('sys',${JSONObject.quote(msg)})", null) } }
        )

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

    override fun onResume() { super.onResume(); if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) faceEngine?.start(this) }
    override fun onPause() { faceEngine?.stop(); super.onPause() }
    override fun onDestroy() {
        wakeWordFlag = false; liveCamStream = false; camStreamHandler.removeCallbacksAndMessages(null)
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
        @JavascriptInterface fun hasGeminiKey(): Boolean = sec.hasSecret("gemini_key")
        @JavascriptInterface fun saveGeminiKey(k: String) { sec.saveSecret("gemini_key", k.trim()) }
        @JavascriptInterface fun pickAvatar() { runOnUiThread { try { imgLauncher.launch("image/*") } catch (_: Throwable) {} } }
        @JavascriptInterface fun pickDocToRead() { runOnUiThread { try { docLauncher.launch("image/*") } catch (_: Throwable) {} } }
        @JavascriptInterface fun openDialer() { try { startActivity(Intent(Intent.ACTION_DIAL).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Throwable) {} }
        @JavascriptInterface fun enrollOwnerFace() { faceEngine?.startEnrollment(); runOnUiThread { webView.evaluateJavascript("window.onMayaEvent('sys','📸 Camera ki taraf 2 sec dekhein...')", null) } }
        @JavascriptInterface fun setCameraActive(on: Boolean) { runOnUiThread { if (on) faceEngine?.start(this@MainActivity) else faceEngine?.stop() } }
        @JavascriptInterface fun setLiveMute(m: Boolean) { mutedFlag = m; liveClient?.muted = m; MayaVoiceService.instance?.updateBubbleState(m, false) }
        @JavascriptInterface fun setVoiceLock(on: Boolean) { voiceLockFlag = on; liveClient?.ownerVoiceOnly = on }
        @JavascriptInterface fun sendLiveCamSnap() { faceEngine?.latestB64?.let { Thread { liveClient?.sendImageFrame(it) }.start() } }
        @JavascriptInterface fun setLiveCamStream(on: Boolean) {
            liveCamStream = on; camStreamHandler.removeCallbacksAndMessages(null)
            if (on) camStreamHandler.postDelayed(object : Runnable { override fun run() { if (liveCamStream && liveClient?.isRunning() == true && faceEngine?.active == true) faceEngine?.latestB64?.let { Thread { liveClient?.sendImageFrame(it) }.start() }; if (liveCamStream) camStreamHandler.postDelayed(this, 3500L) } }, 1500L)
        }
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
                    val sys = "You are MAYA (age ${c.optString("age","21")}), ${c.optString("userName","Usama")}'s warm Pakistani female AI companion. Speak natural short Roman Urdu/Urdu & English. ${c.optString("custom","")}. Weather=$cachedWeather, Bat=$bat%, Time=${Date()}.\nMemories:\n$memStr\nRecent:\n$histStr\nWORLD INFO RULE: ALWAYS call web_search for current news, scores, prices, or live facts! Use tools immediately: web_search, play_youtube, call_contact, send_whatsapp, open_map, control_device, screen_control, set_alarm, look_at_camera, save_memory, save_note, add_reminder, go_to_sleep."
                    if (liveClient == null) {
                        liveClient = MayaLiveClient(this@MainActivity,
                            onStatus = { txt, mode -> MayaVoiceService.instance?.updateBubbleState(mutedFlag, mode=="speaking"); runOnUiThread { webView.evaluateJavascript("window.setHoloStatus(${JSONObject.quote(txt)},${JSONObject.quote(mode)})", null) } },
                            onTranscript = { role, txt -> if (role=="user"||role=="maya") db.addMessage(role, txt); runOnUiThread { webView.evaluateJavascript("window.onMayaEvent(${JSONObject.quote(role)},${JSONObject.quote(txt)})", null) } },
                            onToolCall = { name, args ->
                                val out = when (name) {
                                    "web_search" -> callRestSearchOrChat(gKey, args.optString("query"), true)
                                    "play_youtube" -> executeMobileAction("PLAY_YOUTUBE", args.optString("query"))
                                    "call_contact" -> resolveAndCall(args.optString("target"))
                                    "send_whatsapp" -> sendWhatsApp(args.optString("target"), args.optString("message"))
                                    "set_alarm" -> setAlarmOrTimer(args.optString("mode"), args.optString("hour"), args.optString("minute"), args.optString("label"))
                                    "open_map" -> executeMobileAction("OPEN_MAP", args.optString("place"))
                                    "screen_control", "control_device" -> executeMobileAction(args.optString("action"), args.optString("target"))
                                    "look_at_camera" -> { val b = faceEngine?.latestB64; if (b != null) { liveClient?.sendImageFrame(b); "Camera image sent." } else "Camera is off" }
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
                    val greet = if (initialCmd.isNotBlank()) initialCmd else "Usama ne app open ki hai. Weather ($cachedWeather) aur recent chat dekh kar ek naya, natural chhota greeting bolo."
                    liveClient?.start(gKey, sys, greet)
                } catch (e: Throwable) { runOnUiThread { webView.evaluateJavascript("window.onMayaEvent('sys',${JSONObject.quote("Live Err: ${e.message}")})", null) } }
            }.start()
        }
        fun callRestSearchOrChat(gKey: String, q: String, useSearch: Boolean, imageB64: String? = null): String {
            val parts = JSONArray().put(JSONObject().put("text", q))
            if (imageB64 != null) parts.put(JSONObject().put("inlineData", JSONObject().put("mimeType", "image/jpeg").put("data", imageB64)))
            val payload = JSONObject().put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", "Give accurate, up-to-date answers in clear Roman Urdu/English.")))).put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            if (useSearch) payload.put("tools", JSONArray().put(JSONObject().put("googleSearch", JSONObject())))
            var err = "Search error"
            for (m in listOf("gemini-3.5-flash-lite", "gemini-3.8-flash", "gemini-3.1-flash-lite")) {
                try {
                    val conn = (URL("https://generativelanguage.googleapis.com/v1beta/models/$m:generateContent").openConnection() as HttpURLConnection).apply { requestMethod = "POST"; setRequestProperty("Content-Type", "application/json"); setRequestProperty("x-goog-api-key", gKey); doOutput = true; connectTimeout = 10000; readTimeout = 18000 }
                    OutputStreamWriter(conn.outputStream).use { it.write(payload.toString()) }
                    val code = conn.responseCode; val resp = BufferedReader(InputStreamReader(if (code in 200..299) conn.inputStream else conn.errorStream)).use { it.readText() }
                    val root = JSONObject(resp)
                    if (code in 200..299) {
                        val pArr = root.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")
                        val sb = StringBuilder(); for (i in 0 until pArr.length()) pArr.getJSONObject(i).optString("text").takeIf { it.isNotBlank() }?.let { sb.append(it).append(" ") }
                        if (sb.isNotBlank()) return sb.toString().trim()
                    }
                    err = root.optJSONObject("error")?.optString("message") ?: "HTTP $code"; if (code == 401) break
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
                if (mode.equals("TIMER", true)) { val s = ((hStr.toIntOrNull()?:0)*60)+(mStr.toIntOrNull()?:1)*60; startActivity(Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, s.coerceAtLeast(10)).putExtra(AlarmClock.EXTRA_MESSAGE, lbl.ifBlank{"MAYA Timer"}).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); "Timer opened" }
                else { val h=(hStr.toIntOrNull()?:7).coerceIn(0,23); val m=(mStr.toIntOrNull()?:0).coerceIn(0,59); startActivity(Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, h).putExtra(AlarmClock.EXTRA_MINUTES, m).putExtra(AlarmClock.EXTRA_MESSAGE, lbl.ifBlank{"MAYA Alarm"}).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); "Alarm set for $h:$m" }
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
                    "OPEN_APP" -> { if (target.contains("maya",true)) { runOnUiThread { ctx.startActivity(Intent(this@MainActivity, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)) }; "Returned to MAYA" } else { val pm = packageManager; val apps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0)) else @Suppress("DEPRECATION") pm.getInstalledApplications(PackageManager.GET_META_DATA); var ok=false; for (a in apps) if (pm.getApplicationLabel(a).toString().contains(target,true)) { pm.getLaunchIntentForPackage(a.packageName)?.let{it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);ctx.startActivity(it);ok=true}; break }; if(ok) "Opened $target" else "App $target not found" } }
                    else -> "Unsupported: $action"
                }
            } catch (e: Throwable) { "Action error: ${e.message}" }
        }
    }
}
