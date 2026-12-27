package com.maya.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ImageFormat
import android.hardware.camera2.*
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
    private val chatHistory = mutableListOf<JSONObject>()
    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val oldHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try { File(filesDir, "last_crash.txt").writeText(e.stackTraceToString().take(800)) } catch (_: Exception) {}
            oldHandler?.uncaughtException(t, e)
        }
        try {
            window.statusBarColor = Color.parseColor("#040a14")
            window.navigationBarColor = Color.parseColor("#040a14")
        } catch (_: Exception) {}
        webView = WebView(this)
        setContentView(webView)
        webView.settings.apply { javaScriptEnabled = true; domStorageEnabled = true; allowFileAccess = true }
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                val f = File(filesDir, "last_crash.txt")
                if (f.exists()) {
                    val err = f.readText().lines().take(3).joinToString(" ")
                    f.delete()
                    webView.evaluateJavascript("window.onMayaReply(${JSONObject.quote("Last error fixed: $err")},'','')", null)
                }
            }
        }
        webView.addJavascriptInterface(MayaBridge(), "MayaNative")
        webView.loadUrl("file:///android_asset/maya_hud.html")
        try { tts = TextToSpeech(this, this) } catch (_: Exception) {}
        try { setupSpeechRecognizer() } catch (_: Exception) {}
        fetchLiveWeather()
        try { permLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA, Manifest.permission.CALL_PHONE)) } catch (_: Exception) {}
    }

    private fun fetchLiveWeather() {
        Thread {
            try {
                var lat = 31.5204; var lon = 74.3587; var city = "PK"
                try { val ipJson = JSONObject(URL("https://ipapi.co/json/").readText()); lat = ipJson.optDouble("latitude", lat); lon = ipJson.optDouble("longitude", lon); city = ipJson.optString("city", city) } catch (_: Exception) {}
                val wJson = JSONObject(URL("https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&current_weather=true").readText()).getJSONObject("current_weather")
                cachedWeather = "$city ${wJson.getDouble("temperature").toInt()}°C"; pushTelemetry()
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
        } catch (_: Exception) {}
    }
    private fun captureFrontCameraBase64(): String? {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return null
        val camManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val frontId = camManager.cameraIdList.firstOrNull { id ->
            camManager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        } ?: return null
        val latch = CountDownLatch(1)
        val done = AtomicBoolean(false)
        var base64Result: String? = null
        val bgThread = HandlerThread("MayaCam").apply { start() }
        val bgHandler = Handler(bgThread.looper)
        var camDevice: CameraDevice? = null
        val reader = ImageReader.newInstance(320, 240, ImageFormat.JPEG, 2)
        var frameCount = 0
        reader.setOnImageAvailableListener({ r ->
            try {
                if (done.get()) return@setOnImageAvailableListener
                val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    frameCount++
                    if (frameCount >= 3 && done.compareAndSet(false, true)) {
                        val buf = img.planes[0].buffer
                        val bytes = ByteArray(buf.remaining())
                        buf.get(bytes)
                        base64Result = Base64.encodeToString(bytes, Base64.NO_WRAP)
                        latch.countDown()
                    }
                } finally {
                    try { img.close() } catch (_: Throwable) {}
                }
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
        } catch (_: Throwable) {
        } finally {
            done.set(true)
            bgHandler.post {
                try { camDevice?.close() } catch (_: Throwable) {}
                try { reader.close() } catch (_: Throwable) {}
                try { bgThread.quitSafely() } catch (_: Throwable) {}
            }
        }
        return base64Result
    }

    private fun setupSpeechRecognizer() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
        speechRecognizer?.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(p: Bundle?) { isListening = true; runOnUiThread { webView.evaluateJavascript("window.setHoloStatus('🎙 Maya is listening','listening')", null) } }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() { isListening = false; runOnUiThread { webView.evaluateJavascript("window.setHoloStatus('⚡ Maya is thinking','')", null) } }
            override fun onError(e: Int) { isListening = false; runOnUiThread { webView.evaluateJavascript("window.setHoloStatus('🎙 Tap Maya to Speak','')", null) } }
            override fun onResults(res: Bundle?) { isListening = false; val spoken = res?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: ""; runOnUiThread { webView.evaluateJavascript("window.onVoiceResult(${JSONObject.quote(spoken)})", null) } }
            override fun onPartialResults(p: Bundle?) {}
            override fun onEvent(t: Int, p: Bundle?) {}
        })
    }

    private fun startMicNow() {
        runOnUiThread {
            try {
                stopAudioInternal()
                if (speechRecognizer == null) setupSpeechRecognizer()
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply { putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM); putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ur-PK") }
                speechRecognizer?.startListening(intent)
            } catch (_: Throwable) {}
        }
    }

    override fun onInit(status: Int) {
        try {
            if (status == TextToSpeech.SUCCESS) {
                isTtsReady = true
                hasUrduTts = (tts?.isLanguageAvailable(Locale("ur", "PK")) ?: -1) >= TextToSpeech.LANG_AVAILABLE
                tts?.setPitch(1.1f)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) { runOnUiThread { webView.evaluateJavascript("window.setHoloStatus('🔊 Maya is speaking','speaking')", null) } }
                    override fun onError(id: String?) {}
                    override fun onDone(id: String?) { runOnUiThread { webView.evaluateJavascript("window.setHoloStatus('🎙 Tap Maya to Speak','')", null); if (autoTalkFlag) Handler(Looper.getMainLooper()).postDelayed({ startMicNow() }, 350) } }
                })
            }
        } catch (_: Throwable) {}
    }

    private fun stopAudioInternal() {
        try { tts?.stop() } catch (_: Throwable) {}
        try { mediaPlayer?.stop() } catch (_: Throwable) {}
        try { mediaPlayer?.release() } catch (_: Throwable) {}
        mediaPlayer = null
        runOnUiThread { webView.evaluateJavascript("window.setHoloStatus('🎙 Tap Maya to Speak','')", null) }
    }

    private fun speakSmart(displayReply: String, voiceText: String, voiceLang: String, voiceKey: String, voiceId: String, voiceOn: Boolean, allowAuto: Boolean) {
        autoTalkFlag = allowAuto
        if (!voiceOn) { if (allowAuto) Handler(Looper.getMainLooper()).postDelayed({ startMicNow() }, 350); return }
        stopAudioInternal()

        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            if (am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) == 0) {
                runOnUiThread { webView.evaluateJavascript("window.onMayaReply('🔊 Phone ka Media Volume 0 hai Usama, volume tez karo!','','')", null) }
            }
        } catch (_: Throwable) {}

        val safeText = voiceText.ifBlank { displayReply }

        if (voiceKey.isNotBlank()) {
            val useEleven = voiceKey.startsWith("sk_") && !voiceKey.startsWith("sk_car_")
            try {
                if (!useEleven) {
                    val hasUrduScript = safeText.any { it in '\u0600'..'\u06FF' }
                    val cLang = when {
                        voiceLang == "en" -> "en"
                        hasUrduScript -> "ur"
                        else -> "hi"
                    }
                    val conn = (URL("https://api.cartesia.ai/tts/bytes").openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        setRequestProperty("X-API-Key", voiceKey)
                        setRequestProperty("Cartesia-Version", "2026-08-14")
                        setRequestProperty("Content-Type", "application/json")
                        doOutput = true; connectTimeout = 15000; readTimeout = 15000
                    }
                    val vId = if (voiceId.isNotBlank() && !voiceId.startsWith("EXA")) voiceId else "57dcab65-68ac-45a6-8480-6c4c52ec1cd1"
                    val body = JSONObject()
                        .put("model_id", "sonic-3.6")
                        .put("transcript", safeText)
                        .put("voice", vId)
                        .put("output_format", JSONObject().put("container", "wav").put("encoding", "pcm_s16le").put("sample_rate", 44100))
                        .put("language", cLang)
                    OutputStreamWriter(conn.outputStream).use { it.write(body.toString()) }
                    val code = conn.responseCode
                    if (code in 200..299) {
                        val file = File(cacheDir, "maya_voice.wav"); conn.inputStream.use { input -> FileOutputStream(file).use { input.copyTo(it) } }
                        runOnUiThread {
                            try {
                                mediaPlayer = MediaPlayer().apply { setDataSource(file.absolutePath); prepare(); setOnCompletionListener { webView.evaluateJavascript("window.setHoloStatus('🎙 Tap Maya to Speak','')", null); if (autoTalkFlag) Handler(Looper.getMainLooper()).postDelayed({ startMicNow() }, 350) }; start() }
                                webView.evaluateJavascript("window.setHoloStatus('🔊 Maya is speaking','speaking')", null)
                            } catch (e: Throwable) { stopAudioInternal() }
                        }
                        return
                    } else {
                        val errBody = try { BufferedReader(InputStreamReader(conn.errorStream)).readText().take(120) } catch (_: Throwable) { "" }
                        runOnUiThread { webView.evaluateJavascript("window.onMayaReply(${JSONObject.quote("Voice API ($code): $errBody")},'','')", null) }
                    }
                } else {
                    val conn = (URL("https://api.elevenlabs.io/v1/text-to-speech/$voiceId").openConnection() as HttpURLConnection).apply { requestMethod = "POST"; setRequestProperty("xi-api-key", voiceKey); setRequestProperty("Content-Type", "application/json"); doOutput = true }
                    OutputStreamWriter(conn.outputStream).use { it.write(JSONObject().put("text", safeText).put("model_id", "eleven_flash_v2_5").toString()) }
                    if (conn.responseCode in 200..299) {
                        val file = File(cacheDir, "maya_voice.mp3"); conn.inputStream.use { input -> FileOutputStream(file).use { input.copyTo(it) } }
                        runOnUiThread {
                            try {
                                mediaPlayer = MediaPlayer().apply { setDataSource(file.absolutePath); prepare(); setOnCompletionListener { webView.evaluateJavascript("window.setHoloStatus('🎙 Tap Maya to Speak','')", null); if (autoTalkFlag) Handler(Looper.getMainLooper()).postDelayed({ startMicNow() }, 350) }; start() }
                                webView.evaluateJavascript("window.setHoloStatus('🔊 Maya is speaking','speaking')", null)
                            } catch (_: Throwable) { stopAudioInternal() }
                        }
                        return
                    }
                }
            } catch (e: Throwable) {
                runOnUiThread { webView.evaluateJavascript("window.onMayaReply(${JSONObject.quote("Voice Error: ${e.message}")},'','')", null) }
            }
        }

        runOnUiThread {
            if (!isTtsReady) {
                try { tts = TextToSpeech(this, this) } catch (_: Throwable) {}
                return@runOnUiThread
            }
            try {
                val hasHindi = (tts?.isLanguageAvailable(Locale("hi", "IN")) ?: -1) >= TextToSpeech.LANG_AVAILABLE
                val targetLoc = when { voiceLang == "ur" && hasUrduTts -> Locale("ur", "PK"); voiceLang == "ur" && hasHindi -> Locale("hi", "IN"); else -> Locale("en", "US") }
                tts?.language = targetLoc
                val txtToSpeak = (if (voiceLang == "ur" && hasUrduTts) safeText else displayReply).ifBlank { displayReply }
                val res = tts?.speak(txtToSpeak, TextToSpeech.QUEUE_FLUSH, Bundle().apply { putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, "MAYA") }, "MAYA")
                if (res != TextToSpeech.SUCCESS) {
                    tts?.language = Locale.getDefault()
                    tts?.speak(displayReply, TextToSpeech.QUEUE_FLUSH, null, "MAYA")
                }
            } catch (_: Throwable) {}
        }
    }

    override fun onDestroy() { try { speechRecognizer?.destroy() } catch (_: Throwable) {}; stopAudioInternal(); try { tts?.shutdown() } catch (_: Throwable) {}; super.onDestroy() }
    inner class MayaBridge {
        @JavascriptInterface fun refreshTelemetry() = pushTelemetry()
        @JavascriptInterface fun stopAllAudio() = runOnUiThread { autoTalkFlag = false; stopAudioInternal() }
        @JavascriptInterface fun clearHistory() { synchronized(chatHistory) { chatHistory.clear() } }
        @JavascriptInterface fun toggleListening() { if (isListening) runOnUiThread { try { speechRecognizer?.stopListening() } catch (_: Throwable) {}; isListening = false } else startMicNow() }
        @JavascriptInterface fun toggleFlashlight(on: Boolean) { try { val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager; for (id in cm.cameraIdList) { if (cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true) { cm.setTorchMode(id, on); break } } } catch (_: Throwable) {} }
        @JavascriptInterface fun openSettings(type: String) { try { startActivity(Intent(if (type == "wifi") Settings.ACTION_WIFI_SETTINGS else Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Throwable) {} }
        @JavascriptInterface fun proactiveGreet(gKey: String, elKey: String, elVoice: String, stateJson: String) { processInternal("[SYSTEM EVENT: User just opened the app. Look at the camera image if attached, check time/weather/battery, and greet the user warmly FIRST like a real friend!]", gKey, elKey, elVoice, stateJson, true) }
        @JavascriptInterface fun processCommand(text: String, gKey: String, elKey: String, elVoice: String, stateJson: String) { processInternal(text, gKey, elKey, elVoice, stateJson, false) }

        private fun processInternal(userText: String, gKey: String, elKey: String, elVoice: String, stateJson: String, isProactive: Boolean) {
            Thread {
                try {
                    val st = JSONObject(stateJson); val charCfg = st.getJSONObject("charCfg"); val memArr = st.getJSONArray("memories"); val skills = st.getJSONObject("skills")
                    val aware = st.optBoolean("awarenessOn", true); val useCam = st.optBoolean("camOn", false) && aware; val voiceOn = st.optBoolean("voiceOn", true); val autoTalk = st.optBoolean("autoTalkOn", true)
                    val photoB64 = if (useCam) captureFrontCameraBase64() else null
                    val bat = (getSystemService(Context.BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                    val memStr = (0 until memArr.length()).joinToString("\n") { "- ${memArr.getString(it)}" }
                    val sysPrompt = "You are MAYA (age ${charCfg.optString("age","21")}), living inside ${charCfg.optString("userName","Usama")}'s Android phone. Personality: Warm, expressive, playful, caring real human best friend. Talk in short natural Roman Urdu (call him Usama naturally). ${charCfg.optString("custom","")}. Awareness (${if(aware) "ON" else "OFF"}): Time=${Date()}, Weather=$cachedWeather, Battery=${bat}%. If a camera photo is attached, notice Usama warmly. Memories:\n$memStr\nMobile Skills (${skills.optBoolean("mob",true)}). Return ONLY JSON: {\"action\":\"OPEN_APP\"|\"TORCH_ON\"|\"TORCH_OFF\"|\"CALL\"|\"WIFI_SETTINGS\"|\"NONE\",\"target\":\"\",\"display_reply\":\"\",\"voice_lang\":\"ur\"|\"en\",\"voice_text\":\"\",\"new_memory\":\"\",\"save_note\":\"\"}"
                    val parts = JSONArray().put(JSONObject().put("text", userText))
                    if (photoB64 != null) parts.put(JSONObject().put("inlineData", JSONObject().put("mimeType", "image/jpeg").put("data", photoB64)))
                    val contents = JSONArray(); synchronized(chatHistory) { for (m in chatHistory) contents.put(m); contents.put(JSONObject().put("role", "user").put("parts", parts)) }
                    val payload = JSONObject().apply { put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sysPrompt)))); put("contents", contents); put("generationConfig", JSONObject().put("responseMimeType", "application/json")) }
                    val resJson = callGeminiApi(gKey, payload)
                    val action = resJson.optString("action", "NONE"); val target = resJson.optString("target", ""); val reply = resJson.optString("display_reply", "Ji Usama!")
                    val vLang = resJson.optString("voice_lang", "ur"); val vText = if (elKey.isNotBlank()) reply else resJson.optString("voice_text", reply)
                    val newMem = if (skills.optBoolean("mem", true)) resJson.optString("new_memory", "") else ""; val note = resJson.optString("save_note", "")
                    if (skills.optBoolean("mob", true)) executeMobileAction(action, target)
                    synchronized(chatHistory) { if (!isProactive) chatHistory.add(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", userText)))); chatHistory.add(JSONObject().put("role", "model").put("parts", JSONArray().put(JSONObject().put("text", reply)))); while (chatHistory.size > 16) chatHistory.removeAt(0) }
                    runOnUiThread { webView.evaluateJavascript("window.onMayaReply(${JSONObject.quote(reply)}, ${JSONObject.quote(newMem)}, ${JSONObject.quote(note)})", null) }
                    speakSmart(reply, vText, vLang, elKey, elVoice, voiceOn, autoTalk && action == "NONE")
                } catch (e: Exception) {
                    runOnUiThread { webView.evaluateJavascript("window.setHoloStatus('🎙 Tap Maya to Speak','')", null); webView.evaluateJavascript("window.onMayaReply(${JSONObject.quote("Masla aa gaya Usama: ${e.message}")},'','')", null) }
                }
            }.start()
        }

        @JavascriptInterface fun generateWorldBrief(gKey: String, memJson: String) {
            Thread {
                try {
                    val sys = "Create 3 short personalized items ('Three things for you') + 'TODAY SUMMARY' for Usama based on weather $cachedWeather and memories $memJson. Return JSON: {\"items\":[{\"title\":\"...\",\"body\":\"...\"}],\"summary\":\"...\"}"
                    val payload = JSONObject().apply { put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sys)))); put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", "Brief me"))))); put("generationConfig", JSONObject().put("responseMimeType", "application/json")) }
                    val res = callGeminiApi(gKey, payload); val items = res.optJSONArray("items") ?: JSONArray(); val sb = StringBuilder()
                    for (i in 0 until items.length()) { val it = items.getJSONObject(i); sb.append("<div class='card'><h4>◈ ${it.optString("title")}</h4><p>${it.optString("body")}</p></div>") }
                    sb.append("<div class='card' style='border-color:#00eaff'><h4>TODAY'S SUMMARY</h4><p>${res.optString("summary")}</p></div>")
                    runOnUiThread { webView.evaluateJavascript("window.onWorldResult(${JSONObject.quote(sb.toString())})", null) }
                } catch (_: Exception) {}
            }.start()
        }

        @JavascriptInterface fun generateVisual(topic: String, gKey: String) {
            Thread {
                try {
                    val sys = "Create a glowing cyan SVG diagram (viewBox='0 0 340 200', transparent bg, white readable text, #00eaff lines). Return JSON: {\"svg\":\"<svg ...>...</svg>\"}"
                    val payload = JSONObject().apply { put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sys)))); put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", topic))))); put("generationConfig", JSONObject().put("responseMimeType", "application/json")) }
                    val res = callGeminiApi(gKey, payload)
                    runOnUiThread { webView.evaluateJavascript("window.onVisualResult(${JSONObject.quote(res.optString("svg", "<span>Try again</span>"))})", null) }
                } catch (_: Exception) {}
            }.start()
        }

        private fun callGeminiApi(gKey: String, payload: JSONObject): JSONObject {
            try { payload.optJSONObject("generationConfig")?.put("thinkingConfig", JSONObject().put("thinkingLevel", "low")) } catch (_: Exception) {}
            val models = listOf("gemini-3.5-flash-lite", "gemini-3.8-flash", "gemini-3.1-flash-lite")
            var lastErr = "API Error"
            for (model in models) {
                try {
                    val conn = (URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent").openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"; setRequestProperty("Content-Type", "application/json"); setRequestProperty("x-goog-api-key", gKey); doOutput = true; connectTimeout = 20000; readTimeout = 45000
                    }
                    OutputStreamWriter(conn.outputStream).use { it.write(payload.toString()) }
                    val code = conn.responseCode
                    val resp = BufferedReader(InputStreamReader(if (code in 200..299) conn.inputStream else conn.errorStream)).use { it.readText() }
                    val root = JSONObject(resp)
                    if (code in 200..299) {
                        val raw = root.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts").getJSONObject(0).getString("text")
                        return JSONObject(raw.replace("```json", "").replace("```", "").trim())
                    }
                    lastErr = root.optJSONObject("error")?.optString("message") ?: "HTTP $code"
                    if (code == 401) break
                } catch (e: Exception) { lastErr = e.message ?: "Network timeout" }
            }
            throw RuntimeException(lastErr)
        }

        private fun executeMobileAction(action: String, target: String) {
            try {
                when (action) {
                    "TORCH_ON" -> toggleFlashlight(true); "TORCH_OFF" -> toggleFlashlight(false); "WIFI_SETTINGS" -> openSettings("wifi")
                    "CALL" -> if (target.isNotBlank()) startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$target")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    "OPEN_APP" -> { val pm = packageManager; val apps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0)) else @Suppress("DEPRECATION") pm.getInstalledApplications(PackageManager.GET_META_DATA); for (app in apps) { if (pm.getApplicationLabel(app).toString().contains(target, ignoreCase = true)) { pm.getLaunchIntentForPackage(app.packageName)?.let { it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(it); return } } } }
                }
            } catch (_: Throwable) {}
        }
    }
}
