package com.maya.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ImageFormat
import android.hardware.camera2.*
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.ImageReader
import android.media.MediaPlayer
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.*
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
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
import java.util.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {
    private lateinit var webView: WebView
    private var tts: TextToSpeech? = null
    private var isTtsReady = false
    private var hasUrduTts = false
    private var mediaPlayer: MediaPlayer? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var liveClient: MayaLiveClient? = null
    private var isListening = false
    private var isSpeakingNow = false
    private var autoTalkFlag = false
    private var wakeModeActive = false
    private var inWakeCmdWindow = false
    private var cachedWeather = "26°C Clear"
    private var lastSpokenText = ""
    private var savedVKey = ""
    private var savedVId = ""
    private var wakeLock: PowerManager.WakeLock? = null
    private val chatHistory = mutableListOf<JSONObject>()

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }
    private val imgLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            Thread {
                try {
                    val bmp = android.graphics.BitmapFactory.decodeStream(contentResolver.openInputStream(uri))
                    val scaled = android.graphics.Bitmap.createScaledBitmap(bmp, 300, 300, true)
                    val baos = ByteArrayOutputStream()
                    scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, baos)
                    val b64 = "data:image/jpeg;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                    runOnUiThread { webView.evaluateJavascript("window.setCustomAvatar(${JSONObject.quote(b64)})", null) }
                } catch (_: Throwable) {}
            }.start()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try { window.statusBarColor = Color.parseColor("#08101a"); window.navigationBarColor = Color.parseColor("#060c14") } catch (_: Throwable) {}
        val rootLayout = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#060c14")) }
        webView = WebView(this); rootLayout.addView(webView); setContentView(rootLayout)
        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom); insets
        }
        webView.settings.apply { javaScriptEnabled = true; domStorageEnabled = true; allowFileAccess = true }
        webView.webViewClient = WebViewClient()
        webView.addJavascriptInterface(MayaBridge(), "MayaNative")
        webView.loadUrl("file:///android_asset/maya_hud.html")
        try { tts = TextToSpeech(this, this) } catch (_: Throwable) {}
        try { setupSpeechRecognizer() } catch (_: Throwable) {}
        fetchLiveWeather()
        MayaVoiceService.onBubbleTap = { runOnUiThread { if (isListening) { try { speechRecognizer?.stopListening() } catch (_: Throwable) {}; isListening = false } else startMicNow() } }
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA, Manifest.permission.CALL_PHONE, Manifest.permission.READ_CONTACTS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) perms.add(Manifest.permission.POST_NOTIFICATIONS)
        try { permLauncher.launch(perms.toTypedArray()) } catch (_: Throwable) {}
    }

    private fun fetchLiveWeather() {
        Thread {
            try {
                var lat = 31.5204; var lon = 74.3587; var city = "PK"
                try { val ip = JSONObject(URL("https://ipapi.co/json/").readText()); lat = ip.optDouble("latitude", lat); lon = ip.optDouble("longitude", lon); city = ip.optString("city", city) } catch (_: Exception) {}
                val w = JSONObject(URL("https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&current_weather=true").readText()).getJSONObject("current_weather")
                cachedWeather = "$city ${w.getDouble("temperature").toInt()}°C"; pushTelemetry()
            } catch (_: Exception) {}
        }.start()
    }

    private fun pushTelemetry() {
        try {
            val bat = (getSystemService(Context.BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            val net = when { caps == null -> "OFF"; caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"; caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "4G/5G"; else -> "ON" }
            val payload = JSONObject().apply { put("battery", bat); put("network", net); put("weather", cachedWeather) }.toString()
            runOnUiThread { webView.evaluateJavascript("window.onTelemetryUpdate(${JSONObject.quote(payload)})", null) }
        } catch (_: Throwable) {}
    }
    private fun captureFrontCameraBase64(): String? {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return null
        val camManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val frontId = camManager.cameraIdList.firstOrNull { id -> camManager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT } ?: return null
        val latch = CountDownLatch(1); val done = AtomicBoolean(false); var base64Result: String? = null
        val bgThread = HandlerThread("MayaCam").apply { start() }; val bgHandler = Handler(bgThread.looper)
        var camDevice: CameraDevice? = null; val reader = ImageReader.newInstance(320, 240, ImageFormat.JPEG, 2); var frameCount = 0
        reader.setOnImageAvailableListener({ r ->
            try {
                if (done.get()) return@setOnImageAvailableListener
                val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                try { frameCount++; if (frameCount >= 3 && done.compareAndSet(false, true)) { val buf = img.planes[0].buffer; val bytes = ByteArray(buf.remaining()); buf.get(bytes); base64Result = Base64.encodeToString(bytes, Base64.NO_WRAP); latch.countDown() } } finally { try { img.close() } catch (_: Throwable) {} }
            } catch (_: Throwable) {}
        }, bgHandler)
        try {
            @SuppressLint("MissingPermission")
            camManager.openCamera(frontId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    camDevice = camera
                    try {
                        val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(reader.surface); set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON) }
                        @Suppress("DEPRECATION")
                        camera.createCaptureSession(listOf(reader.surface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(session: CameraCaptureSession) { try { if (!done.get()) session.setRepeatingRequest(req.build(), null, bgHandler) } catch (_: Throwable) {} }
                            override fun onConfigureFailed(session: CameraCaptureSession) { latch.countDown() }
                        }, bgHandler)
                    } catch (_: Throwable) { latch.countDown() }
                }
                override fun onDisconnected(camera: CameraDevice) { try { camera.close() } catch (_: Throwable) {}; latch.countDown() }
                override fun onError(camera: CameraDevice, error: Int) { try { camera.close() } catch (_: Throwable) {}; latch.countDown() }
            }, bgHandler)
            latch.await(2200, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {} finally {
            done.set(true); bgHandler.post { try { camDevice?.close() } catch (_: Throwable) {}; try { reader.close() } catch (_: Throwable) {}; try { bgThread.quitSafely() } catch (_: Throwable) {} }
        }
        return base64Result
    }

    private fun isWakeWord(txt: String): Boolean {
        val low = txt.lowercase()
        return listOf("maya", "maiya", "mayaa", "meya", "maia", "miya", "مایا", "مایہ", "مايا", "میاں", "مای").any { low.contains(it) }
    }

    private fun setupSpeechRecognizer() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        try { speechRecognizer?.destroy() } catch (_: Throwable) {}
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
        speechRecognizer?.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(p: Bundle?) { isListening = true; runOnUiThread { webView.evaluateJavascript("window.setHoloStatus('Listening','listening')", null) } }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() { isListening = false; runOnUiThread { webView.evaluateJavascript("window.setHoloStatus('Thinking...','')", null) } }
            override fun onError(e: Int) {
                isListening = false
                runOnUiThread { webView.evaluateJavascript("window.setHoloStatus('Listening','')", null) }
                if (wakeModeActive && !isSpeakingNow && e != SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                    if (e == SpeechRecognizer.ERROR_CLIENT || e == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                        runOnUiThread { setupSpeechRecognizer() }
                    }
                    val delay = if (e == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || e == SpeechRecognizer.ERROR_AUDIO) 1500L else 500L
                    Handler(Looper.getMainLooper()).postDelayed({ if (wakeModeActive && !isSpeakingNow && !isListening) startMicNow() }, delay)
                }
            }
            override fun onResults(res: Bundle?) {
                isListening = false
                val list = res?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: arrayListOf()
                val spoken = list.firstOrNull() ?: ""
                if (wakeModeActive && !inWakeCmdWindow) {
                    val matched = list.firstOrNull { isWakeWord(it) }
                    if (matched != null) {
                        try { android.media.ToneGenerator(AudioManager.STREAM_MUSIC, 85).startTone(android.media.ToneGenerator.TONE_PROP_BEEP, 130) } catch (_: Throwable) {}
                        val rest = matched.replace(Regex("(?i)(hey|ok|hello|hi)?\\s*(maya|maiya|mayaa|meya|maia|miya|مایا|مایہ|مايا|میاں|مای)[,\\s]*"), "").trim()
                        if (rest.length >= 2) {
                            runOnUiThread { webView.evaluateJavascript("window.onVoiceResult(${JSONObject.quote(rest)})", null) }
                        } else {
                            inWakeCmdWindow = true
                            Thread { speakSmart("Ji Usama, bolo!", "جی اسامہ، بولو!", "ur", savedVKey, savedVId, true, true) }.start()
                        }
                    } else {
                        Handler(Looper.getMainLooper()).postDelayed({ if (wakeModeActive && !isSpeakingNow && !isListening) startMicNow() }, 450)
                    }
                } else {
                    inWakeCmdWindow = false
                    runOnUiThread { webView.evaluateJavascript("window.onVoiceResult(${JSONObject.quote(spoken)})", null) }
                }
            }
            override fun onPartialResults(p: Bundle?) {}
            override fun onEvent(t: Int, p: Bundle?) {}
        })
    }

    private fun startMicNow() {
        runOnUiThread {
            try {
                if (isSpeakingNow || isListening) return@runOnUiThread
                if (speechRecognizer == null) setupSpeechRecognizer()
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ur-PK")
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 800L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 800L)
                }
                speechRecognizer?.startListening(intent)
            } catch (_: Throwable) {}
        }
    }

    override fun onInit(status: Int) {
        try {
            if (status == TextToSpeech.SUCCESS) {
                isTtsReady = true; hasUrduTts = (tts?.isLanguageAvailable(Locale("ur", "PK")) ?: -1) >= TextToSpeech.LANG_COUNTRY_AVAILABLE
                tts?.setAudioAttributes(AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).setUsage(AudioAttributes.USAGE_MEDIA).build())
                tts?.setPitch(1.1f)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) { isSpeakingNow = true; runOnUiThread { webView.evaluateJavascript("window.setHoloStatus('Speaking','speaking')", null) } }
                    override fun onError(id: String?) { isSpeakingNow = false }
                    override fun onError(id: String?, errorCode: Int) {
                        isSpeakingNow = false
                        runOnUiThread {
                            if (id == "MAYA" && lastSpokenText.isNotBlank()) { try { tts?.language = Locale("en", "US"); tts?.speak(lastSpokenText, TextToSpeech.QUEUE_FLUSH, null, "MAYA_FB") } catch (_: Throwable) {} }
                        }
                    }
                    override fun onDone(id: String?) {
                        isSpeakingNow = false
                        runOnUiThread { webView.evaluateJavascript("window.setHoloStatus('Listening','listening')", null); if (autoTalkFlag || wakeModeActive) Handler(Looper.getMainLooper()).postDelayed({ startMicNow() }, 400) }
                    }
                })
            }
        } catch (_: Throwable) {}
    }

    private fun stopAudioInternal() { isSpeakingNow = false; try { tts?.stop() } catch (_: Throwable) {}; try { mediaPlayer?.stop() } catch (_: Throwable) {}; try { mediaPlayer?.release() } catch (_: Throwable) {}; mediaPlayer = null }

    private fun speakSmart(displayReply: String, voiceText: String, voiceLang: String, voiceKey: String, voiceId: String, voiceOn: Boolean, allowAuto: Boolean) {
        autoTalkFlag = allowAuto
        if (!voiceOn) { if (allowAuto || wakeModeActive) Handler(Looper.getMainLooper()).postDelayed({ startMicNow() }, 400); return }
        stopAudioInternal()
        runOnUiThread { try { speechRecognizer?.cancel(); isListening = false } catch (_: Throwable) {} }
        isSpeakingNow = true; lastSpokenText = displayReply
        val safeText = voiceText.ifBlank { displayReply }

        if (voiceKey.isNotBlank()) {
            val useEleven = voiceKey.startsWith("sk_") && !voiceKey.startsWith("sk_car_")
            try {
                if (!useEleven) {
                    val hasUr = safeText.any { it in '\u0600'..'\u06FF' }
                    val cLang = when { voiceLang == "en" -> "en"; hasUr -> "ur"; else -> "hi" }
                    val conn = (URL("https://api.cartesia.ai/tts/bytes").openConnection() as HttpURLConnection).apply { requestMethod = "POST"; setRequestProperty("X-API-Key", voiceKey); setRequestProperty("Cartesia-Version", "2026-08-14"); setRequestProperty("Content-Type", "application/json"); doOutput = true; connectTimeout = 15000; readTimeout = 15000 }
                    val vId = if (voiceId.isNotBlank() && !voiceId.startsWith("EXA")) voiceId else "ec1e269e-9ca0-402f-8a18-58e0e022355a"
                    val body = JSONObject().put("model_id", "sonic-3.6").put("transcript", safeText).put("voice", JSONObject().put("mode", "id").put("id", vId)).put("output_format", JSONObject().put("container", "mp3").put("sample_rate", 44100).put("bit_rate", 128000)).put("language", cLang)
                    OutputStreamWriter(conn.outputStream).use { it.write(body.toString()) }
                    if (conn.responseCode in 200..299) {
                        val file = File(cacheDir, "maya_voice.mp3"); conn.inputStream.use { i -> FileOutputStream(file).use { i.copyTo(it) } }
                        if (file.length() > 100) {
                            runOnUiThread {
                                try {
                                    mediaPlayer = MediaPlayer().apply {
                                        setAudioAttributes(AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).setUsage(AudioAttributes.USAGE_MEDIA).build())
                                        setDataSource(file.absolutePath); prepare()
                                        setOnCompletionListener { isSpeakingNow = false; webView.evaluateJavascript("window.setHoloStatus('Listening','listening')", null); if (autoTalkFlag || wakeModeActive) Handler(Looper.getMainLooper()).postDelayed({ startMicNow() }, 400) }
                                        start()
                                    }
                                    webView.evaluateJavascript("window.setHoloStatus('Speaking','speaking')", null)
                                } catch (_: Throwable) { stopAudioInternal() }
                            }; return
                        }
                    }
                }
            } catch (_: Throwable) {}
        }
        runOnUiThread {
            if (!isTtsReady) { isSpeakingNow = false; return@runOnUiThread }
            try {
                tts?.language = if (voiceLang == "ur" && hasUrduTts) Locale("ur", "PK") else Locale("en", "US")
                val txt = (if (voiceLang == "ur" && hasUrduTts) safeText else displayReply).ifBlank { displayReply }
                val res = tts?.speak(txt, TextToSpeech.QUEUE_FLUSH, Bundle().apply { putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, "MAYA") }, "MAYA")
                if (res != TextToSpeech.SUCCESS) { tts?.language = Locale("en", "US"); tts?.speak(displayReply, TextToSpeech.QUEUE_FLUSH, null, "MAYA_FB") }
            } catch (_: Throwable) { isSpeakingNow = false }
        }
    }
    override fun onDestroy() { wakeModeActive = false; try { liveClient?.stop() } catch (_: Throwable) {}; try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Throwable) {}; try { speechRecognizer?.destroy() } catch (_: Throwable) {}; stopAudioInternal(); try { tts?.shutdown() } catch (_: Throwable) {}; super.onDestroy() }
    inner class MayaBridge {
        @JavascriptInterface fun refreshTelemetry() = pushTelemetry()
        @JavascriptInterface fun pickAvatar() { runOnUiThread { try { imgLauncher.launch("image/*") } catch (_: Throwable) {} } }
        @JavascriptInterface fun stopAllAudio() = runOnUiThread { autoTalkFlag = false; stopAudioInternal() }
        @JavascriptInterface fun clearHistory() { synchronized(chatHistory) { chatHistory.clear() } }
        @JavascriptInterface fun toggleListening() { inWakeCmdWindow = true; if (isListening) runOnUiThread { try { speechRecognizer?.stopListening() } catch (_: Throwable) {}; isListening = false } else startMicNow() }
        @JavascriptInterface fun testVoice(vKey: String, vId: String) { Thread { speakSmart("Assalam o Alaikum Usama, meri aawaz bilkul theek aa rahi hai!", "السلام علیکم اسامہ، میری آواز بالکل ٹھیک آ رہی ہے!", "ur", vKey, vId, true, false) }.start() }
        @JavascriptInterface fun setWakeMode(on: Boolean, vKey: String, vId: String) {
            savedVKey = vKey; savedVId = vId
            wakeModeActive = on; inWakeCmdWindow = false
            if (on) {
                try {
                    val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                    if (wakeLock == null) wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Maya:WakeLock")
                    if (wakeLock?.isHeld == false) wakeLock?.acquire(60 * 60 * 1000L)
                } catch (_: Throwable) {}
                try { ContextCompat.startForegroundService(this@MainActivity, Intent(this@MainActivity, MayaVoiceService::class.java)) } catch (_: Throwable) {}
                startMicNow()
            } else {
                try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Throwable) {}
                try { startService(Intent(this@MainActivity, MayaVoiceService::class.java).setAction("STOP")) } catch (_: Throwable) {}
                runOnUiThread { try { speechRecognizer?.cancel(); isListening = false } catch (_: Throwable) {} }
            }
        }
        @JavascriptInterface fun startLiveCall(gKey: String, stateJson: String) {
            runOnUiThread {
                stopAudioInternal()
                try { speechRecognizer?.cancel(); isListening = false } catch (_: Throwable) {}
                try { ContextCompat.startForegroundService(this@MainActivity, Intent(this@MainActivity, MayaVoiceService::class.java)) } catch (_: Throwable) {}
            }
            Thread {
                try {
                    val st = JSONObject(stateJson); val c = st.getJSONObject("charCfg"); val memArr = st.getJSONArray("memories")
                    val memStr = (0 until memArr.length()).joinToString("\n") { "- ${memArr.getString(it)}" }
                    val sys = "You are MAYA (age ${c.optString("age","21")}), ${c.optString("userName","Usama")}'s warm, caring, human-like AI companion. Speak naturally in conversational Roman Urdu / Urdu and English mix, with short lively sentences and real emotion! ${c.optString("custom","")}. Memories:\n$memStr\nCurrent Weather: $cachedWeather, Time: ${Date()}. Use your tools whenever Usama asks to play a YouTube song, call someone, open a map location, control his phone, or remember something."
                    if (liveClient == null) {
                        liveClient = MayaLiveClient(
                            this@MainActivity,
                            onStatus = { txt, mode -> runOnUiThread { webView.evaluateJavascript("window.setHoloStatus(${JSONObject.quote(txt)},${JSONObject.quote(mode)})", null) } },
                            onTranscript = { role, txt ->
                                runOnUiThread {
                                    if (role == "maya") webView.evaluateJavascript("window.onMayaReply(${JSONObject.quote(txt)},'','','','')", null)
                                    else if (role == "user") webView.evaluateJavascript("document.getElementById('callTranscript').innerText=${JSONObject.quote(txt)};addLog('user',${JSONObject.quote(txt)})", null)
                                    else webView.evaluateJavascript("addLog('sys',${JSONObject.quote(txt)})", null)
                                }
                            },
                            onToolCall = { name, args ->
                                when (name) {
                                    "play_youtube" -> { executeMobileAction("PLAY_YOUTUBE", args.optString("query")); "Playing ${args.optString("query")} on YouTube" }
                                    "call_contact" -> resolveAndCall(args.optString("target")) ?: "Done"
                                    "open_map" -> { executeMobileAction("OPEN_MAP", args.optString("place")); "Showing ${args.optString("place")} on Google Maps" }
                                    "control_device" -> { executeMobileAction(args.optString("action"), args.optString("target")); "Done" }
                                    "save_memory" -> { val f = args.optString("fact"); runOnUiThread { webView.evaluateJavascript("window.onMayaReply('Saved memory',${JSONObject.quote(f)},'','','')", null) }; "Remembered: $f" }
                                    else -> "OK"
                                }
                            }
                        )
                    }
                    liveClient?.start(gKey, sys)
                } catch (e: Throwable) {
                    runOnUiThread { webView.evaluateJavascript("addLog('sys',${JSONObject.quote("Live Start Err: ${e.message}")})", null) }
                }
            }.start()
        }
        @JavascriptInterface fun endLiveCall() {
            Thread { liveClient?.stop() }.start()
            if (!wakeModeActive) try { startService(Intent(this@MainActivity, MayaVoiceService::class.java).setAction("STOP")) } catch (_: Throwable) {}
        }
        @JavascriptInterface fun setLiveMute(m: Boolean) { liveClient?.muted = m }
        @JavascriptInterface fun setLiveSpeaker(s: Boolean) { liveClient?.setSpeaker(s) }
        @JavascriptInterface fun sendLiveCamSnap() { Thread { captureFrontCameraBase64()?.let { liveClient?.sendImageFrame(it) } }.start() }
        @JavascriptInterface fun startCallMode() {}
        @JavascriptInterface fun endCallMode() { endLiveCall() }
        @JavascriptInterface fun minimizeWithBubble() {
            runOnUiThread {
                if (!Settings.canDrawOverlays(this@MainActivity)) { try { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) } catch (_: Throwable) {} }
                else { try { ContextCompat.startForegroundService(this@MainActivity, Intent(this@MainActivity, MayaVoiceService::class.java)) } catch (_: Throwable) {}; moveTaskToBack(true) }
            }
        }
        @JavascriptInterface fun proactiveGreet(gKey: String, vKey: String, vId: String, st: String) { processInternal("[SYSTEM EVENT: App opened. Notice camera photo if present, time, weather & greet Usama warmly!]", gKey, vKey, vId, st, true) }
        @JavascriptInterface fun processCommand(t: String, gKey: String, vKey: String, vId: String, st: String) { processInternal(t, gKey, vKey, vId, st, false) }

        private fun processInternal(userText: String, gKey: String, vKey: String, vId: String, stateJson: String, isPro: Boolean) {
            Thread {
                try {
                    val st = JSONObject(stateJson); val c = st.getJSONObject("charCfg"); val memArr = st.getJSONArray("memories"); val sk = st.getJSONObject("skills")
                    val aware = st.optBoolean("awarenessOn", true); val useCam = st.optBoolean("camOn", false) && aware; val voiceOn = st.optBoolean("voiceOn", true); val autoTalk = st.optBoolean("autoTalkOn", false)
                    savedVKey = vKey; savedVId = vId
                    val needsCam = isPro || Regex("(?i)(dekho|dekh|cam|chehra|face|look|see|kya hai|lag raha|lag rahi|photo|video|haath|dikhao)").containsMatchIn(userText)
                    val photoB64 = if (useCam && needsCam) captureFrontCameraBase64() else null
                    val bat = (getSystemService(Context.BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                    val memStr = (0 until memArr.length()).joinToString("\n") { "- ${memArr.getString(it)}" }
                    val sysPrompt = "You are MAYA (age ${c.optString("age","21")}), ${c.optString("userName","Usama")}'s warm, loving AI companion inside his phone. ${c.optString("custom","")}. Awareness(${if(aware)"ON" else "OFF"}): Time=${Date()}, Weather=$cachedWeather, Bat=${bat}%. Memories:\n$memStr\nActions:\n- PLAY_YOUTUBE: target=ONLY the song/video name (e.g. 'Pasoori'). NEVER use OPEN_APP when user wants to play/listen/search a song or video on YouTube!\n- OPEN_MAP: target=place/city/address name (when user wants to go somewhere or find location)\n- CALL: target=contact name or phone number\n- OPEN_APP: target=app name\n- TORCH_ON / TORCH_OFF / WIFI_SETTINGS / NONE\nReturn ONLY JSON: {\"action\":\"PLAY_YOUTUBE\"|\"OPEN_MAP\"|\"CALL\"|\"OPEN_APP\"|\"TORCH_ON\"|\"TORCH_OFF\"|\"WIFI_SETTINGS\"|\"NONE\",\"target\":\"\",\"display_reply\":\"short warm Roman Urdu\",\"voice_lang\":\"ur\"|\"en\",\"voice_text\":\"clean Urdu script or English\",\"new_memory\":\"\",\"delete_memory\":\"\",\"save_note\":\"\",\"add_todo\":\"\"}"
                    val parts = JSONArray().put(JSONObject().put("text", userText))
                    if (photoB64 != null) parts.put(JSONObject().put("inlineData", JSONObject().put("mimeType", "image/jpeg").put("data", photoB64)))
                    val contents = JSONArray(); synchronized(chatHistory) { for (m in chatHistory) contents.put(m); contents.put(JSONObject().put("role", "user").put("parts", parts)) }
                    val payload = JSONObject().apply { put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sysPrompt)))); put("contents", contents); put("generationConfig", JSONObject().put("responseMimeType", "application/json").put("thinkingConfig", JSONObject().put("thinkingLevel", "low"))) }
                    val res = callGeminiApi(gKey, payload)
                    val act = res.optString("action", "NONE"); val tgt = res.optString("target", "")
                    var reply = res.optString("display_reply", "Ji Usama!"); val vLang = res.optString("voice_lang", "ur")
                    var vText = if (vKey.isNotBlank()) reply else res.optString("voice_text", reply)

                    if (sk.optBoolean("mob", true) && act == "CALL") {
                        val contactRes = resolveAndCall(tgt)
                        if (contactRes != null) { reply = contactRes; vText = contactRes }
                    } else if (sk.optBoolean("mob", true)) {
                        executeMobileAction(act, tgt)
                    }

                    synchronized(chatHistory) { if (!isPro) chatHistory.add(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", userText)))); chatHistory.add(JSONObject().put("role", "model").put("parts", JSONArray().put(JSONObject().put("text", reply)))); while (chatHistory.size > 8) chatHistory.removeAt(0) }
                    runOnUiThread { webView.evaluateJavascript("window.onMayaReply(${JSONObject.quote(reply)},${JSONObject.quote(res.optString("new_memory",""))},${JSONObject.quote(res.optString("delete_memory",""))},${JSONObject.quote(res.optString("save_note",""))},${JSONObject.quote(res.optString("add_todo",""))})", null) }
                    speakSmart(reply, vText, vLang, vKey, vId, voiceOn, autoTalk && act == "NONE")
                } catch (e: Exception) { runOnUiThread { webView.evaluateJavascript("window.setHoloStatus('Listening','')", null); webView.evaluateJavascript("window.onMayaReply(${JSONObject.quote("Masla aa gaya: ${e.message}")},'','','','')", null) } }
            }.start()
        }

        private fun resolveAndCall(target: String): String? {
            if (target.isBlank()) return "Usama, kis ko call karni hai naam ya number batayein."
            val digitsOnly = target.filter { it.isDigit() || it == '+' }
            var finalNum = if (digitsOnly.length >= 5) digitsOnly else ""
            var matchedName = target
            if (finalNum.isEmpty()) {
                if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
                    return "Usama, phone Settings me Contacts permission allow karein taake main naam se call kar sakoon."
                }
                val cur = contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER), null, null, null)
                cur?.use {
                    var bestNum = ""
                    while (it.moveToNext()) {
                        val n = it.getString(0) ?: continue
                        val num = it.getString(1) ?: continue
                        if (n.equals(target, ignoreCase = true)) { matchedName = n; finalNum = num; break }
                        if (bestNum.isEmpty() && n.contains(target, ignoreCase = true)) { matchedName = n; bestNum = num }
                    }
                    if (finalNum.isEmpty()) finalNum = bestNum
                }
            }
            if (finalNum.isEmpty()) return "Usama, contacts me '$target' naam ka number nahi mila."
            Handler(Looper.getMainLooper()).postDelayed({
                try {
                    val hasCallPerm = ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
                    val callIntent = Intent(if (hasCallPerm) Intent.ACTION_CALL else Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(finalNum)}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(callIntent)
                } catch (_: Throwable) {}
            }, 1300)
            return if (finalNum == digitsOnly) "Ji Usama, $finalNum par call mila rahi hoon." else "Ji Usama, $matchedName ko call mila rahi hoon."
        }

        private fun callGeminiApi(gKey: String, payload: JSONObject): JSONObject {
            val models = listOf("gemini-3.5-flash-lite", "gemini-3.8-flash", "gemini-3.1-flash-lite"); var lastErr = "API Error"
            for (model in models) {
                try {
                    val tLvl = if (model.contains("lite")) "minimal" else "low"
                    payload.optJSONObject("generationConfig")?.put("thinkingConfig", JSONObject().put("thinkingLevel", tLvl))
                    val conn = (URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent").openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"; setRequestProperty("Content-Type", "application/json"); setRequestProperty("x-goog-api-key", gKey); doOutput = true; connectTimeout = 8000; readTimeout = 15000
                    }
                    OutputStreamWriter(conn.outputStream).use { it.write(payload.toString()) }
                    val code = conn.responseCode; val resp = BufferedReader(InputStreamReader(if (code in 200..299) conn.inputStream else conn.errorStream)).use { it.readText() }
                    val root = JSONObject(resp)
                    if (code in 200..299) { val raw = root.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts").getJSONObject(0).getString("text"); return JSONObject(raw.replace("```json", "").replace("```", "").trim()) }
                    lastErr = root.optJSONObject("error")?.optString("message") ?: "HTTP $code"; if (code == 401) break
                } catch (e: Exception) { lastErr = e.message ?: "Timeout" }
            }
            throw RuntimeException(lastErr)
        }

        private fun executeMobileAction(action: String, target: String) {
            try {
                when (action) {
                    "PLAY_YOUTUBE" -> {
                        val q = target.replace("youtube", "", ignoreCase = true).trim().ifBlank { "trending song" }
                        var vid: String? = null
                        try {
                            val c = (URL("https://www.youtube.com/results?search_query=${Uri.encode(q)}").openConnection() as HttpURLConnection).apply {
                                setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                                connectTimeout = 5000; readTimeout = 5000
                            }
                            val html = BufferedReader(InputStreamReader(c.inputStream)).use { it.readText() }
                            val m = Regex("\"videoRenderer\":\\{\"videoId\":\"([a-zA-Z0-9_-]{11})\"").find(html)
                                ?: Regex("\"videoId\":\"([a-zA-Z0-9_-]{11})\"").find(html)
                            vid = m?.groupValues?.get(1)
                        } catch (_: Throwable) {}
                        if (vid != null) {
                            val playIt = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=$vid")).apply {
                                setPackage("com.google.android.youtube"); addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            try { startActivity(playIt) } catch (_: Throwable) {
                                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=$vid")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }
                        } else {
                            val srch = Intent(Intent.ACTION_SEARCH).apply {
                                setPackage("com.google.android.youtube"); putExtra(SearchManager.QUERY, q); addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            try { startActivity(srch) } catch (_: Throwable) {
                                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(q)}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }
                        }
                    }
                    "OPEN_MAP" -> {
                        if (target.isNotBlank()) {
                            val map = Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=${Uri.encode(target)}")).apply { setPackage("com.google.android.apps.maps"); addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                            try { startActivity(map) } catch (_: Throwable) {
                                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/maps/search/?api=1&query=${Uri.encode(target)}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }
                        }
                    }
                    "TORCH_ON", "TORCH_OFF" -> { val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager; for (id in cm.cameraIdList) { if (cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true) { cm.setTorchMode(id, action == "TORCH_ON"); break } } }
                    "WIFI_SETTINGS" -> startActivity(Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    "OPEN_APP" -> { val pm = packageManager; val apps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0)) else @Suppress("DEPRECATION") pm.getInstalledApplications(PackageManager.GET_META_DATA); for (app in apps) { if (pm.getApplicationLabel(app).toString().contains(target, ignoreCase = true)) { pm.getLaunchIntentForPackage(app.packageName)?.let { it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(it); return } } } }
                }
            } catch (_: Throwable) {}
        }
    }
}
