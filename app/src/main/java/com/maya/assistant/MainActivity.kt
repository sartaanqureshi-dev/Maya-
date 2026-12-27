package com.maya.assistant

import android.Manifest
import android.annotation.SuppressLint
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
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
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
    private var isListening = false
    private var autoTalkFlag = false
    private var cachedWeather = "26°C Clear"
    private var lastSpokenText = ""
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
        val rootLayout = android.widget.FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#060c14")) }
        webView = WebView(this); rootLayout.addView(webView); setContentView(rootLayout)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { v, insets ->
            val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars() or androidx.core.view.WindowInsetsCompat.Type.ime())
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
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA, Manifest.permission.CALL_PHONE)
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

    private fun setupSpeechRecognizer() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
        speechRecognizer?.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(p: Bundle?) { isListening = true; runOnUiThread { webView.evaluateJavascript("window.setHoloStatus('Listening','listening')", null) } }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() { isListening = false; runOnUiThread { webView.evaluateJavascript("window.setHoloStatus('Thinking...','')", null) } }
            override fun onError(e: Int) { isListening = false; runOnUiThread { webView.evaluateJavascript("window.setHoloStatus('Listening','')", null) } }
            override fun onResults(res: Bundle?) { isListening = false; val spoken = res?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: ""; runOnUiThread { webView.evaluateJavascript("window.onVoiceResult(${JSONObject.quote(spoken)})", null) } }
            override fun onPartialResults(p: Bundle?) {}
            override fun onEvent(t: Int, p: Bundle?) {}
        })
    }

    private fun startMicNow() {
        runOnUiThread {
            try { stopAudioInternal(); if (speechRecognizer == null) setupSpeechRecognizer(); val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply { putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM); putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ur-PK") }; speechRecognizer?.startListening(intent) } catch (_: Throwable) {}
        }
    }

    override fun onInit(status: Int) {
        try {
            if (status == TextToSpeech.SUCCESS) {
                isTtsReady = true; hasUrduTts = (tts?.isLanguageAvailable(Locale("ur", "PK")) ?: -1) >= TextToSpeech.LANG_COUNTRY_AVAILABLE
                tts?.setAudioAttributes(AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).setUsage(AudioAttributes.USAGE_MEDIA).build())
                tts?.setPitch(1.1f)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) { runOnUiThread { webView.evaluateJavascript("window.setHoloStatus('Speaking','speaking')", null) } }
                    override fun onError(id: String?) {}
                    override fun onError(id: String?, errorCode: Int) { runOnUiThread { if (id == "MAYA" && lastSpokenText.isNotBlank()) { try { tts?.language = Locale("en", "US"); tts?.speak(lastSpokenText, TextToSpeech.QUEUE_FLUSH, null, "MAYA_FB") } catch (_: Throwable) {} } else webView.evaluateJavascript("window.onMayaReply('🔊 TTS Play Err: $errorCode','','','','')", null) } }
                    override fun onDone(id: String?) { runOnUiThread { webView.evaluateJavascript("window.setHoloStatus('Listening','listening')", null); if (autoTalkFlag) Handler(Looper.getMainLooper()).postDelayed({ startMicNow() }, 350) } }
                })
            } else runOnUiThread { webView.evaluateJavascript("window.onMayaReply('🔊 Phone TTS Init Err: $status','','','','')", null) }
        } catch (_: Throwable) {}
    }

    private fun stopAudioInternal() { try { tts?.stop() } catch (_: Throwable) {}; try { mediaPlayer?.stop() } catch (_: Throwable) {}; try { mediaPlayer?.release() } catch (_: Throwable) {}; mediaPlayer = null }
    private fun speakSmart(displayReply: String, voiceText: String, voiceLang: String, voiceKey: String, voiceId: String, voiceOn: Boolean, allowAuto: Boolean) {
        autoTalkFlag = allowAuto
        if (!voiceOn) { if (allowAuto) Handler(Looper.getMainLooper()).postDelayed({ startMicNow() }, 350); return }
        stopAudioInternal()
        runOnUiThread { try { speechRecognizer?.cancel(); isListening = false } catch (_: Throwable) {} }
        lastSpokenText = displayReply
        try { val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager; if (am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) runOnUiThread { webView.evaluateJavascript("window.onMayaReply('🔊 Media Volume 0 hai!','','','','')", null) } } catch (_: Throwable) {}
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
                    val code = conn.responseCode
                    if (code in 200..299) {
                        val file = File(cacheDir, "maya_voice.mp3"); conn.inputStream.use { i -> FileOutputStream(file).use { i.copyTo(it) } }
                        if (file.length() > 100) {
                            runOnUiThread {
                                try {
                                    mediaPlayer = MediaPlayer().apply { setAudioAttributes(AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).setUsage(AudioAttributes.USAGE_MEDIA).build()); setDataSource(file.absolutePath); prepare(); setOnCompletionListener { webView.evaluateJavascript("window.setHoloStatus('Listening','listening')", null); if (autoTalkFlag) Handler(Looper.getMainLooper()).postDelayed({ startMicNow() }, 350) }; start() }
                                    webView.evaluateJavascript("window.setHoloStatus('Speaking','speaking')", null)
                                } catch (e: Throwable) { webView.evaluateJavascript("window.onMayaReply(${JSONObject.quote("Player Err: ${e.message}")},'','','','')", null); stopAudioInternal() }
                            }; return
                        }
                    } else {
                        val eb = try { BufferedReader(InputStreamReader(conn.errorStream)).readText().take(120) } catch (_: Throwable) { "" }
                        runOnUiThread { webView.evaluateJavascript("window.onMayaReply(${JSONObject.quote("Cartesia ($code): $eb")},'','','','')", null) }
                    }
                } else {
                    val conn = (URL("https://api.elevenlabs.io/v1/text-to-speech/$voiceId").openConnection() as HttpURLConnection).apply { requestMethod = "POST"; setRequestProperty("xi-api-key", voiceKey); setRequestProperty("Content-Type", "application/json"); doOutput = true }
                    OutputStreamWriter(conn.outputStream).use { it.write(JSONObject().put("text", safeText).put("model_id", "eleven_flash_v2_5").toString()) }
                    val eCode = conn.responseCode
                    if (eCode in 200..299) {
                        val file = File(cacheDir, "maya_voice.mp3"); conn.inputStream.use { i -> FileOutputStream(file).use { i.copyTo(it) } }
                        runOnUiThread {
                            try {
                                mediaPlayer = MediaPlayer().apply { setAudioAttributes(AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).setUsage(AudioAttributes.USAGE_MEDIA).build()); setDataSource(file.absolutePath); prepare(); setOnCompletionListener { if (autoTalkFlag) Handler(Looper.getMainLooper()).postDelayed({ startMicNow() }, 350) }; start() }
                                webView.evaluateJavascript("window.setHoloStatus('Speaking','speaking')", null)
                            } catch (_: Throwable) { stopAudioInternal() }
                        }; return
                    } else runOnUiThread { webView.evaluateJavascript("window.onMayaReply('ElevenLabs Err: HTTP $eCode','','','','')", null) }
                }
            } catch (e: Throwable) { runOnUiThread { webView.evaluateJavascript("window.onMayaReply(${JSONObject.quote("Voice Err: ${e.message}")},'','','','')", null) } }
        }
        runOnUiThread {
            if (!isTtsReady) { webView.evaluateJavascript("window.onMayaReply('🔊 Phone TTS ready nahi','','','','')", null); try { tts = TextToSpeech(this, this) } catch (_: Throwable) {}; return@runOnUiThread }
            try {
                tts?.language = if (voiceLang == "ur" && hasUrduTts) Locale("ur", "PK") else Locale("en", "US")
                val txt = (if (voiceLang == "ur" && hasUrduTts) safeText else displayReply).ifBlank { displayReply }
                val res = tts?.speak(txt, TextToSpeech.QUEUE_FLUSH, Bundle().apply { putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, "MAYA") }, "MAYA")
                if (res != TextToSpeech.SUCCESS) { tts?.language = Locale("en", "US"); tts?.speak(displayReply, TextToSpeech.QUEUE_FLUSH, null, "MAYA_FB") }
            } catch (e: Throwable) { webView.evaluateJavascript("window.onMayaReply(${JSONObject.quote("TTS Err: ${e.message}")},'','','','')", null) }
        }
    }
    override fun onDestroy() { try { speechRecognizer?.destroy() } catch (_: Throwable) {}; stopAudioInternal(); try { tts?.shutdown() } catch (_: Throwable) {}; super.onDestroy() }
    inner class MayaBridge {
        @JavascriptInterface fun refreshTelemetry() = pushTelemetry()
        @JavascriptInterface fun pickAvatar() { runOnUiThread { try { imgLauncher.launch("image/*") } catch (_: Throwable) {} } }
        @JavascriptInterface fun stopAllAudio() = runOnUiThread { autoTalkFlag = false; stopAudioInternal() }
        @JavascriptInterface fun clearHistory() { synchronized(chatHistory) { chatHistory.clear() } }
        @JavascriptInterface fun toggleListening() { if (isListening) runOnUiThread { try { speechRecognizer?.stopListening() } catch (_: Throwable) {}; isListening = false } else startMicNow() }
        @JavascriptInterface fun testVoice(vKey: String, vId: String) { Thread { speakSmart("Assalam o Alaikum Usama, meri aawaz ab bilkul theek chal rahi hai!", "السلام علیکم اسامہ، میری آواز اب بالکل ٹھیک چل رہی ہے!", "ur", vKey, vId, true, false) }.start() }
        @JavascriptInterface fun startCallMode() { try { ContextCompat.startForegroundService(this@MainActivity, Intent(this@MainActivity, MayaVoiceService::class.java)) } catch (_: Throwable) {}; startMicNow() }
        @JavascriptInterface fun endCallMode() { autoTalkFlag = false; stopAudioInternal(); try { startService(Intent(this@MainActivity, MayaVoiceService::class.java).setAction("STOP")) } catch (_: Throwable) {} }
        @JavascriptInterface fun minimizeWithBubble() {
            runOnUiThread {
                if (!Settings.canDrawOverlays(this@MainActivity)) { try { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) } catch (_: Throwable) {} }
                else { try { ContextCompat.startForegroundService(this@MainActivity, Intent(this@MainActivity, MayaVoiceService::class.java)) } catch (_: Throwable) {}; moveTaskToBack(true) }
            }
        }
        @JavascriptInterface fun proactiveGreet(gKey: String, vKey: String, vId: String, st: String) { processInternal("[SYSTEM EVENT: App just opened. Notice camera photo if present, time, weather & greet Usama warmly first!]", gKey, vKey, vId, st, true) }
        @JavascriptInterface fun processCommand(t: String, gKey: String, vKey: String, vId: String, st: String) { processInternal(t, gKey, vKey, vId, st, false) }

        private fun processInternal(userText: String, gKey: String, vKey: String, vId: String, stateJson: String, isPro: Boolean) {
            Thread {
                try {
                    val st = JSONObject(stateJson); val c = st.getJSONObject("charCfg"); val memArr = st.getJSONArray("memories"); val sk = st.getJSONObject("skills")
                    val aware = st.optBoolean("awarenessOn", true); val useCam = st.optBoolean("camOn", false) && aware; val voiceOn = st.optBoolean("voiceOn", true); val autoTalk = st.optBoolean("autoTalkOn", false)
                    val photoB64 = if (useCam) captureFrontCameraBase64() else null
                    val bat = (getSystemService(Context.BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                    val memStr = (0 until memArr.length()).joinToString("\n") { "- ${memArr.getString(it)}" }
                    val sysPrompt = "You are MAYA (age ${c.optString("age","21")}), ${c.optString("userName","Usama")}'s loving, warm, human-like companion inside his phone. ${c.optString("custom","")}. Awareness(${if(aware)"ON" else "OFF"}): Time=${Date()}, Weather=$cachedWeather, Bat=${bat}%. If photo attached, react warmly to Usama. Memories:\n$memStr\nReturn ONLY JSON: {\"action\":\"OPEN_APP\"|\"TORCH_ON\"|\"TORCH_OFF\"|\"CALL\"|\"WIFI_SETTINGS\"|\"NONE\",\"target\":\"\",\"display_reply\":\"short warm Roman Urdu/English\",\"voice_lang\":\"ur\"|\"en\",\"voice_text\":\"clean Urdu script or English\",\"new_memory\":\"\",\"delete_memory\":\"\",\"save_note\":\"\",\"add_todo\":\"\"}"
                    val parts = JSONArray().put(JSONObject().put("text", userText))
                    if (photoB64 != null) parts.put(JSONObject().put("inlineData", JSONObject().put("mimeType", "image/jpeg").put("data", photoB64)))
                    val contents = JSONArray(); synchronized(chatHistory) { for (m in chatHistory) contents.put(m); contents.put(JSONObject().put("role", "user").put("parts", parts)) }
                    val payload = JSONObject().apply { put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sysPrompt)))); put("contents", contents); put("generationConfig", JSONObject().put("responseMimeType", "application/json").put("thinkingConfig", JSONObject().put("thinkingLevel", "low"))) }
                    val res = callGeminiApi(gKey, payload)
                    val act = res.optString("action", "NONE"); val tgt = res.optString("target", ""); val reply = res.optString("display_reply", "Ji Usama!")
                    val vLang = res.optString("voice_lang", "ur"); val vText = if (vKey.isNotBlank()) reply else res.optString("voice_text", reply)
                    if (sk.optBoolean("mob", true)) executeMobileAction(act, tgt)
                    synchronized(chatHistory) { if (!isPro) chatHistory.add(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", userText)))); chatHistory.add(JSONObject().put("role", "model").put("parts", JSONArray().put(JSONObject().put("text", reply)))); while (chatHistory.size > 16) chatHistory.removeAt(0) }
                    runOnUiThread { webView.evaluateJavascript("window.onMayaReply(${JSONObject.quote(reply)},${JSONObject.quote(res.optString("new_memory",""))},${JSONObject.quote(res.optString("delete_memory",""))},${JSONObject.quote(res.optString("save_note",""))},${JSONObject.quote(res.optString("add_todo",""))})", null) }
                    speakSmart(reply, vText, vLang, vKey, vId, voiceOn, autoTalk && act == "NONE")
                } catch (e: Exception) { runOnUiThread { webView.evaluateJavascript("window.setHoloStatus('Listening','')", null); webView.evaluateJavascript("window.onMayaReply(${JSONObject.quote("Masla aa gaya: ${e.message}")},'','','','')", null) } }
            }.start()
        }

        private fun callGeminiApi(gKey: String, payload: JSONObject): JSONObject {
            val models = listOf("gemini-3.5-flash-lite", "gemini-3.8-flash", "gemini-3.1-flash-lite"); var lastErr = "API Error"
            for (model in models) {
                try {
                    val conn = (URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent").openConnection() as HttpURLConnection).apply { requestMethod = "POST"; setRequestProperty("Content-Type", "application/json"); setRequestProperty("x-goog-api-key", gKey); doOutput = true; connectTimeout = 20000; readTimeout = 45000 }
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
                    "TORCH_ON", "TORCH_OFF" -> { val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager; for (id in cm.cameraIdList) { if (cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true) { cm.setTorchMode(id, action == "TORCH_ON"); break } } }
                    "WIFI_SETTINGS" -> startActivity(Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    "CALL" -> if (target.isNotBlank()) startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$target")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    "OPEN_APP" -> { val pm = packageManager; val apps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0)) else @Suppress("DEPRECATION") pm.getInstalledApplications(PackageManager.GET_META_DATA); for (app in apps) { if (pm.getApplicationLabel(app).toString().contains(target, ignoreCase = true)) { pm.getLaunchIntentForPackage(app.packageName)?.let { it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(it); return } } } }
                }
            } catch (_: Throwable) {}
        }
    }
}
