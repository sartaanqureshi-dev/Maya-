package com.maya.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.*
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Handler
import android.util.Base64
import androidx.core.content.ContextCompat
import okhttp3.*
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class MayaLiveClient(
    private val context: Context,
    private val onStatus: (String, String) -> Unit,
    private val onTranscript: (String, String) -> Unit,
    private val onToolCall: (String, JSONObject) -> String
) {
    private val client = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).pingInterval(20, TimeUnit.SECONDS).build()
    private var ws: WebSocket? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private val running = AtomicBoolean(false)
    private val setupReady = AtomicBoolean(false)
    private val sessionGen = AtomicInteger(0)
    private var manualStop = false
    private var reconnectTries = 0
    private var lastKey = ""; private var lastSys = ""; private var lastGreet = ""; private var lastVoice = "Aoede"
    @Volatile var muted = false
    @Volatile var ownerVoiceOnly = false
    @Volatile var autoSleepIdle = false
    var onAutoSleep: (() -> Unit)? = null
    private var lastActivityMs = System.currentTimeMillis()
    private val voicePrint = MayaVoicePrint(context)
    private val playQueue = LinkedBlockingQueue<ByteArray>()
    private var inBuf = StringBuilder()
    private var outBuf = StringBuilder()

    fun isRunning() = running.get()

    fun start(apiKey: String, sysPrompt: String, greetPrompt: String, voiceName: String = "Aoede") {
        lastVoice = voiceName.ifBlank { "Aoede" }
        if (running.get()) return
        manualStop = false; reconnectTries = 0
        lastKey = apiKey; lastSys = sysPrompt; lastGreet = greetPrompt
        connectInternal(apiKey, sysPrompt, greetPrompt)
    }

    private fun connectInternal(apiKey: String, sysPrompt: String, greetPrompt: String) {
        val gen = sessionGen.incrementAndGet()
        running.set(true); setupReady.set(false); lastActivityMs = System.currentTimeMillis()
        onStatus("Connecting...", "thinking")

        forceLoudspeaker()

        initAudioTrack()
        startPlayThread(gen)

        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        val req = Request.Builder().url(url).addHeader("x-goog-api-key", apiKey).build()
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                reconnectTries = 0
                val tools = JSONArray().put(JSONObject().put("functionDeclarations", JSONArray()
                    .put(fnDecl("web_search", "Search the live internet for current prices (gold, dollar), news, cricket scores, or facts. Pass a concise English search query.", "query"))
                    .put(fnDecl("draw_visual", "Draw an interactive diagram, blueprint, chart, or visual in Visual Hub while explaining it to Usama", "title", "topic"))
                    .put(fnDecl("play_youtube", "Play a song or video on YouTube", "query"))
                    .put(fnDecl("call_contact", "Call a person by contact name or phone number", "target"))
                    .put(fnDecl("send_whatsapp", "Open WhatsApp chat to a contact name or number with pre-filled message", "target", "message"))
                    .put(fnDecl("open_map", "Show location or directions in Google Maps", "place"))
                    .put(fnDecl("control_device", "Control phone: OPEN_APP, TORCH_ON, TORCH_OFF, WIFI_SETTINGS, BLUETOOTH_SETTINGS, LOCATION_SETTINGS, CLOSE_APP, GO_HOME, RETURN_MAYA, VOL_UP, VOL_DOWN, VOL_MUTE, VOL_MAX, BRIGHT_UP, BRIGHT_DOWN", "action", "target"))
                    .put(fnDecl("screen_control", "Screen actions: BACK, RECENTS, NOTIFICATIONS, LOCK_SCREEN, SCREENSHOT, SCROLL_DOWN, SCROLL_UP, CLICK_TEXT, READ_SCREEN, READ_NOTIFICATIONS, TYPE_TEXT", "action", "target"))
                    .put(fnDecl("set_alarm", "Set an alarm or timer: mode ALARM or TIMER, hour (0-23), minute (0-59), label", "mode", "hour", "minute", "label"))
                    .put(fnDecl("look_at_camera", "Capture current camera photo to see Usama or surroundings", "reason"))
                    .put(fnDecl("switch_camera", "Switch live video camera: FRONT (selfie/Usama), BACK (environment/objects behind phone), or OFF", "camera"))
                    .put(fnDecl("run_phone_task", "Autonomously operate ANY app on phone in multiple steps (e.g., open WhatsApp and send a message to someone, open YouTube and play a specific video, toggle hotspot in Settings)", "goal"))
                    .put(fnDecl("see_my_screen", "Take a live screenshot of whatever is currently on Usama's phone screen (photos, reels, errors, chats) so Maya can visually see and discuss it", "question"))
                    .put(fnDecl("translate_screen", "Capture and translate all visible text/content on the current phone screen into natural Roman Urdu or requested language", "targetLanguage"))
                    .put(fnDecl("reply_notification", "Directly reply in background to a recent WhatsApp/SMS notification without opening the app", "targetName", "message"))
                    .put(fnDecl("generate_image", "Generate a creative AI photo, portrait, artwork or wallpaper and display it in Visual Hub", "title", "prompt"))
                    .put(fnDecl("save_memory", "Remember a personal preference or fact about Usama", "fact"))
                    .put(fnDecl("save_note", "Save a note for Usama", "text"))
                    .put(fnDecl("add_reminder", "Add a task or timed reminder (minutesFromNow optional integer string)", "task", "minutesFromNow"))
                    .put(fnDecl("go_to_sleep", "Go to standby mode when Usama says bye, sleep, or chup ho jao", "reason"))
                ))
                val setup = JSONObject().put("setup", JSONObject()
                    .put("model", "models/gemini-live-1")
                    .put("generationConfig", JSONObject()
                        .put("responseModalities", JSONArray().put("AUDIO"))
                        .put("speechConfig", JSONObject().put("voiceConfig", JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", lastVoice))))
                    )
                    .put("inputAudioTranscription", JSONObject())
                    .put("outputAudioTranscription", JSONObject())
                    .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sysPrompt))))
                    .put("tools", tools)
                )
                webSocket.send(setup.toString())
            }
            override fun onMessage(webSocket: WebSocket, text: String) = handleServerMsg(text)
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = handleServerMsg(bytes.utf8())
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!manualStop && running.get() && sessionGen.get() == gen) {
                    onTranscript("sys", "Live Reconnecting (${t.message})...")
                    tryReconnect()
                }
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!manualStop && running.get() && sessionGen.get() == gen) {
                    if (reason.isNotBlank()) onTranscript("sys", "Live Closed ($code): $reason")
                    tryReconnect()
                } else if (sessionGen.get() == gen) { running.set(false); onStatus("Idle", "") }
            }
        })
    }

    private fun tryReconnect() {
        sessionGen.incrementAndGet()
        stopAudioOnly()
        running.set(false)
        if (manualStop || reconnectTries >= 3 || lastKey.isBlank()) { onStatus("Offline", ""); return }
        reconnectTries++
        Handler(context.mainLooper).postDelayed({
            if (!manualStop && !running.get()) connectInternal(lastKey, lastSys, "")
        }, 2500L * reconnectTries)
    }

    private fun fnDecl(name: String, desc: String, vararg params: String): JSONObject {
        val props = JSONObject()
        for (p in params) props.put(p, JSONObject().put("type", "STRING"))
        return JSONObject().put("name", name).put("description", desc).put("parameters",
            JSONObject().put("type", "OBJECT").put("properties", props).put("required", JSONArray().put(params[0])))
    }

    private fun initAudioTrack() {
        try {
            val minOut = AudioTrack.getMinBufferSize(24000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            audioTrack = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(24000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(maxOf(minOut * 4, 16384))
                .setTransferMode(AudioTrack.MODE_STREAM).build()
            audioTrack?.play()
        } catch (_: Throwable) {}
    }
    private fun startPlayThread(gen: Int) {
        Thread {
            while (running.get() && sessionGen.get() == gen) {
                try { val pcm = playQueue.poll(120, TimeUnit.MILLISECONDS) ?: continue; if (sessionGen.get() == gen) audioTrack?.write(pcm, 0, pcm.size) } catch (_: Throwable) {}
            }
        }.start()
    }

    fun interruptPlayback() {
        playQueue.clear()
        try { audioTrack?.pause(); audioTrack?.flush(); audioTrack?.play() } catch (_: Throwable) {}
        outBuf.clear()
        onStatus("Listening", "listening")
    }

    @SuppressLint("MissingPermission")
    private fun startMicStream(gen: Int) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            onTranscript("sys", "Mic permission allow karein!"); return
        }
        Thread {
            try {
                val minIn = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                var rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minIn * 2, 4096))
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    rec.release()
                    rec = AudioRecord(MediaRecorder.AudioSource.MIC, 16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minIn * 2, 4096))
                }
                audioRecord = rec
                try {
                    if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.audioSessionId)?.enabled = true
                    if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(rec.audioSessionId)?.enabled = true
                    if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(rec.audioSessionId)?.enabled = true
                } catch (_: Throwable) {}
                rec.startRecording(); forceLoudspeaker()
                onStatus(if (muted) "Mic Off" else "Listening", if (muted) "muted" else "listening")
                val buf = ByteArray(2048)
                val ring = ByteArrayOutputStream()
                var gateState = 0
                var gateMs = 0L
                while (running.get() && sessionGen.get() == gen) {
                    if (autoSleepIdle && System.currentTimeMillis() - lastActivityMs > 35000L) {
                        try { rec.stop(); rec.release() } catch (_: Throwable) {}; audioRecord = null
                        onAutoSleep?.invoke(); break
                    }
                    val read = rec.read(buf, 0, buf.size)
                    if (read > 0 && voicePrint.rmsEnergy(buf, read) > 0.020f) lastActivityMs = System.currentTimeMillis()
                    if (read > 0 && setupReady.get() && !muted && (ws?.queueSize() ?: 0L) < 512000L) {
                        val useLock = ownerVoiceOnly && voicePrint.hasEnrolled()
                        if (!useLock) {
                            val b64 = Base64.encodeToString(buf, 0, read, Base64.NO_WRAP)
                            ws?.send(JSONObject().put("realtimeInput", JSONObject().put("audio", JSONObject().put("data", b64).put("mimeType", "audio/pcm;rate=16000"))).toString())
                        } else {
                            val now = System.currentTimeMillis()
                            val rms = voicePrint.rmsEnergy(buf, read)
                            when (gateState) {
                                0 -> if (rms > 0.018f) { ring.reset(); ring.write(buf, 0, read); gateState = 1 }
                                1 -> {
                                    ring.write(buf, 0, read)
                                    if (ring.size() >= 12288) {
                                        val bytes = ring.toByteArray()
                                        if (voicePrint.verify(bytes)) {
                                            gateState = 2; gateMs = now
                                            val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                                            ws?.send(JSONObject().put("realtimeInput", JSONObject().put("audio", JSONObject().put("data", b64).put("mimeType", "audio/pcm;rate=16000"))).toString())
                                        } else {
                                            gateState = 3; gateMs = now
                                            onStatus("Other Voice Ignored", "")
                                        }
                                        ring.reset()
                                    }
                                }
                                2 -> {
                                    val b64 = Base64.encodeToString(buf, 0, read, Base64.NO_WRAP)
                                    ws?.send(JSONObject().put("realtimeInput", JSONObject().put("audio", JSONObject().put("data", b64).put("mimeType", "audio/pcm;rate=16000"))).toString())
                                    if (rms > 0.015f) gateMs = now
                                    else if (now - gateMs > 1600L) gateState = 0
                                }
                                3 -> if (now - gateMs > 1400L) { gateState = 0; onStatus("Listening", "listening") }
                            }
                        }
                    }
                }
            } catch (e: Throwable) { if (running.get()) onTranscript("sys", "Mic Err: ${e.message}") }
        }.start()
    }

    fun sendText(txt: String) {
        if (!running.get() || !setupReady.get()) return
        lastActivityMs = System.currentTimeMillis()
        onStatus("Thinking...", "thinking")
        ws?.send(JSONObject().put("clientContent", JSONObject()
            .put("turns", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", txt)))))
            .put("turnComplete", true)).toString())
    }

    fun sendImageFrame(b64Jpeg: String) {
        if (!running.get() || !setupReady.get()) return
        ws?.send(JSONObject().put("realtimeInput", JSONObject().put("video",
            JSONObject().put("data", b64Jpeg).put("mimeType", "image/jpeg"))).toString())
    }

    private fun handleServerMsg(raw: String) {
        try {
            val root = JSONObject(raw)
            if (root.has("setupComplete")) {
                setupReady.set(true)
                startMicStream(sessionGen.get())
                if (lastGreet.isNotBlank()) { sendText(lastGreet); lastGreet = "" }
                return
            }

            root.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { fcs ->
                onStatus("Thinking...", "thinking")
                val resps = JSONArray()
                for (i in 0 until fcs.length()) {
                    val fc = fcs.getJSONObject(i)
                    val out = onToolCall(fc.optString("name"), fc.optJSONObject("args") ?: JSONObject())
                    resps.put(JSONObject().put("id", fc.optString("id")).put("name", fc.optString("name")).put("response", JSONObject().put("result", out)))
                }
                ws?.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", resps)).toString())
            }

            val sc = root.optJSONObject("serverContent") ?: return
            if (sc.optBoolean("interrupted", false)) interruptPlayback()

            sc.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let { inBuf.append(it) }
            sc.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let { outBuf.append(it) }

            sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                if (inBuf.isNotEmpty()) { onTranscript("user", inBuf.toString().trim()); inBuf.clear() }
                for (i in 0 until parts.length()) {
                    val inl = parts.getJSONObject(i).optJSONObject("inlineData") ?: continue
                    if (inl.optString("mimeType").startsWith("audio/pcm")) {
                        lastActivityMs = System.currentTimeMillis(); onStatus("Speaking", "speaking")
                        playQueue.offer(Base64.decode(inl.optString("data"), Base64.DEFAULT))
                    }
                }
            }

            if (sc.optBoolean("turnComplete", false)) {
                if (outBuf.isNotEmpty()) { onTranscript("maya", outBuf.toString().trim()); outBuf.clear() }
                onStatus(if (muted) "Mic Off" else "Listening", if (muted) "muted" else "listening")
            }
        } catch (_: Throwable) {}
    }

    private fun forceLoudspeaker() {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val devs = am.availableCommunicationDevices
                val headset = devs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET || it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_HEADSET }
                val spk = devs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                if (headset == null && spk != null) am.setCommunicationDevice(spk)
            }
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = true
        } catch (_: Throwable) {}
    }

    private fun stopAudioOnly() {
        playQueue.clear()
        try { audioRecord?.stop(); audioRecord?.release() } catch (_: Throwable) {}; audioRecord = null
        try { audioTrack?.pause(); audioTrack?.flush(); audioTrack?.stop(); audioTrack?.release() } catch (_: Throwable) {}; audioTrack = null
        try { val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager; if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) am.clearCommunicationDevice(); @Suppress("DEPRECATION") am.isSpeakerphoneOn = false; am.mode = AudioManager.MODE_NORMAL } catch (_: Throwable) {}
    }

    fun stop() {
        manualStop = true; sessionGen.incrementAndGet(); running.set(false); setupReady.set(false)
        try { ws?.close(1000, "Ended") } catch (_: Throwable) {}; ws = null
        stopAudioOnly()
        onStatus("Idle", "")
    }
}
