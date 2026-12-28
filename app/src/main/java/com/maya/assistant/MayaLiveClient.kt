package com.maya.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.*
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.util.Base64
import androidx.core.content.ContextCompat
import okhttp3.*
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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
    @Volatile var muted = false
    private val playQueue = LinkedBlockingQueue<ByteArray>()
    private var inTextBuf = StringBuilder()
    private var outTextBuf = StringBuilder()

    fun start(apiKey: String, sysPrompt: String) {
        stop()
        running.set(true)
        setupReady.set(false)
        onStatus("Connecting Live...", "")

        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            am.isSpeakerphoneOn = true
        } catch (_: Throwable) {}

        initAudioTrack()
        startPlayThread()

        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        val req = Request.Builder().url(url).build()
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val tools = JSONArray().put(JSONObject().put("functionDeclarations", JSONArray()
                    .put(fnDecl("play_youtube", "Play a song or video on YouTube", "query"))
                    .put(fnDecl("call_contact", "Call a person by contact name or phone number", "target"))
                    .put(fnDecl("open_map", "Show location or navigation in Google Maps", "place"))
                    .put(fnDecl("control_device", "Control phone: action OPEN_APP, TORCH_ON, TORCH_OFF, WIFI_SETTINGS", "action", "target"))
                    .put(fnDecl("save_memory", "Save an important fact about Usama", "fact"))
                ))
                val setup = JSONObject().put("setup", JSONObject()
                    .put("model", "models/gemini-live-1")
                    .put("generationConfig", JSONObject()
                        .put("responseModalities", JSONArray().put("AUDIO"))
                        .put("speechConfig", JSONObject().put("voiceConfig", JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", "Aoede"))))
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
                if (running.get()) {
                    onTranscript("sys", "Live Error: ${t.message}")
                    onStatus("Disconnected", "")
                }
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (running.get() && reason.isNotBlank()) onTranscript("sys", "Live Closed ($code): $reason")
                onStatus("Ended", "")
            }
        })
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
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(24000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(maxOf(minOut * 4, 16384))
                .setTransferMode(AudioTrack.MODE_STREAM).build()
            audioTrack?.play()
        } catch (_: Throwable) {}
    }

    private fun startPlayThread() {
        Thread {
            while (running.get()) {
                try {
                    val pcm = playQueue.poll(150, TimeUnit.MILLISECONDS) ?: continue
                    audioTrack?.write(pcm, 0, pcm.size)
                } catch (_: Throwable) {}
            }
        }.start()
    }
    @SuppressLint("MissingPermission")
    private fun startMicStream() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            onTranscript("sys", "Mic permission allow karein!")
            return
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
                rec.startRecording()
                onStatus("Listening", "listening")
                val buf = ByteArray(2048)
                while (running.get()) {
                    val read = rec.read(buf, 0, buf.size)
                    if (read > 0 && setupReady.get() && !muted && (ws?.queueSize() ?: 0L) < 512000L) {
                        val b64 = Base64.encodeToString(buf, 0, read, Base64.NO_WRAP)
                        val msg = JSONObject().put("realtimeInput", JSONObject().put("audio",
                            JSONObject().put("data", b64).put("mimeType", "audio/pcm;rate=16000")))
                        ws?.send(msg.toString())
                    }
                }
            } catch (e: Throwable) {
                if (running.get()) onTranscript("sys", "Mic Stream Err: ${e.message}")
            }
        }.start()
    }

    fun sendImageFrame(b64Jpeg: String) {
        if (!running.get() || !setupReady.get()) return
        val msg = JSONObject().put("realtimeInput", JSONObject().put("video",
            JSONObject().put("data", b64Jpeg).put("mimeType", "image/jpeg")))
        ws?.send(msg.toString())
    }

    fun setSpeaker(on: Boolean) {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.isSpeakerphoneOn = on
        } catch (_: Throwable) {}
    }

    private fun handleServerMsg(raw: String) {
        try {
            val root = JSONObject(raw)
            if (root.has("setupComplete")) {
                setupReady.set(true)
                startMicStream()
                val greet = JSONObject().put("clientContent", JSONObject()
                    .put("turns", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", "Assalam-o-Alaikum Maya! Main live voice call par hoon, ab mujhse pyar aur natural lehje me baat karo.")))))
                    .put("turnComplete", true))
                ws?.send(greet.toString())
                return
            }

            root.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { fcs ->
                val resps = JSONArray()
                for (i in 0 until fcs.length()) {
                    val fc = fcs.getJSONObject(i)
                    val out = onToolCall(fc.optString("name"), fc.optJSONObject("args") ?: JSONObject())
                    resps.put(JSONObject().put("id", fc.optString("id")).put("name", fc.optString("name")).put("response", JSONObject().put("result", out)))
                }
                ws?.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", resps)).toString())
            }

            val sc = root.optJSONObject("serverContent") ?: return
            if (sc.optBoolean("interrupted", false)) {
                playQueue.clear()
                try { audioTrack?.pause(); audioTrack?.flush(); audioTrack?.play() } catch (_: Throwable) {}
                outTextBuf.clear()
                onStatus("Listening", "listening")
            }

            sc.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let {
                inTextBuf.append(it)
            }
            sc.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let {
                outTextBuf.append(it)
            }

            sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                if (inTextBuf.isNotEmpty()) {
                    onTranscript("user", inTextBuf.toString().trim())
                    inTextBuf.clear()
                }
                for (i in 0 until parts.length()) {
                    val inl = parts.getJSONObject(i).optJSONObject("inlineData") ?: continue
                    if (inl.optString("mimeType").startsWith("audio/pcm")) {
                        val pcm = Base64.decode(inl.optString("data"), Base64.DEFAULT)
                        onStatus("Speaking", "speaking")
                        playQueue.offer(pcm)
                    }
                }
            }

            if (sc.optBoolean("turnComplete", false)) {
                if (outTextBuf.isNotEmpty()) {
                    onTranscript("maya", outTextBuf.toString().trim())
                    outTextBuf.clear()
                }
                onStatus("Listening", "listening")
            }
        } catch (_: Throwable) {}
    }

    fun stop() {
        running.set(false)
        setupReady.set(false)
        playQueue.clear()
        try { ws?.close(1000, "Ended") } catch (_: Throwable) {}
        ws = null
        try { audioRecord?.stop(); audioRecord?.release() } catch (_: Throwable) {}
        audioRecord = null
        try { audioTrack?.pause(); audioTrack?.flush(); audioTrack?.stop(); audioTrack?.release() } catch (_: Throwable) {}
        audioTrack = null
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.isSpeakerphoneOn = false
            am.mode = AudioManager.MODE_NORMAL
        } catch (_: Throwable) {}
    }
}
