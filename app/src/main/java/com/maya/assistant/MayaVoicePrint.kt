package com.maya.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.*
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.*

class MayaVoicePrint(private val context: Context) {
    private val prefs = context.getSharedPreferences("maya_voice_prefs", Context.MODE_PRIVATE)

    fun hasEnrolled(): Boolean = !prefs.getString("profile", null).isNullOrBlank()
    fun clearProfile() { prefs.edit().remove("profile").apply() }

    fun rmsEnergy(bytes: ByteArray, len: Int): Float {
        val n = len / 2; if (n <= 0) return 0f
        var sum = 0.0
        for (i in 0 until n) {
            val s = (((bytes[i * 2 + 1].toInt()) shl 8) or (bytes[i * 2].toInt() and 0xFF)) / 32768f
            sum += s * s
        }
        return sqrt(sum / n).toFloat()
    }

    private fun extractFeatures(bytes: ByteArray): Pair<Float, FloatArray>? {
        val n = bytes.size / 2; if (n < 512) return null
        val samples = FloatArray(n)
        for (i in 0 until n) samples[i] = (((bytes[i * 2 + 1].toInt()) shl 8) or (bytes[i * 2].toInt() and 0xFF)) / 32768f

        val start = (n - 512) / 2
        var bestLag = -1; var bestCorr = 0.42f
        for (lag in 47..200) {
            var num = 0f; var d1 = 0f; var d2 = 0f
            for (i in 0 until 256) {
                val a = samples[start + i]; val b = samples[start + i + lag]
                num += a * b; d1 += a * a; d2 += b * b
            }
            val den = sqrt(d1 * d2).coerceAtLeast(1e-6f)
            val c = num / den
            if (c > bestCorr) { bestCorr = c; bestLag = lag }
        }
        val pitch = if (bestLag > 0) 16000f / bestLag else -1f

        val vec = FloatArray(24)
        val win = 256
        var mean = 0f
        for (b in 0 until 24) {
            val freq = 100.0 * (4200.0 / 100.0).pow(b / 23.0)
            val w = 2.0 * Math.PI * freq / 16000.0
            var re = 0.0; var im = 0.0
            for (i in 0 until win) {
                val ham = 0.54 - 0.46 * cos(2.0 * Math.PI * i / (win - 1))
                val x = samples[start + i] * ham
                re += x * cos(w * i); im -= x * sin(w * i)
            }
            vec[b] = ln(1f + sqrt(re * re + im * im).toFloat())
            mean += vec[b]
        }
        mean /= 24f
        var norm = 0f
        for (b in 0 until 24) { vec[b] -= mean; norm += vec[b] * vec[b] }
        val denom = sqrt(norm).coerceAtLeast(1e-5f)
        for (b in 0 until 24) vec[b] /= denom
        return Pair(pitch, vec)
    }

    fun verify(bytes: ByteArray): Boolean {
        val raw = prefs.getString("profile", null) ?: return true
        val feat = extractFeatures(bytes) ?: return false
        return try {
            val obj = JSONObject(raw)
            val refPitch = obj.optDouble("pitch", -1.0).toFloat()
            if (refPitch > 0f && (feat.first < 0f || abs(feat.first - refPitch) > 42f)) return false

            var bestDot = -1f
            val multi = obj.optJSONArray("samples")
            if (multi != null && multi.length() > 0) {
                for (s in 0 until multi.length()) {
                    val arr = multi.getJSONArray(s)
                    var dot = 0f
                    for (i in 0 until minOf(24, arr.length())) dot += feat.second[i] * arr.getDouble(i).toFloat()
                    if (dot > bestDot) bestDot = dot
                }
                bestDot >= 0.86f
            } else {
                val arr = obj.getJSONArray("vec")
                for (i in 0 until minOf(16, arr.length())) bestDot += feat.second[i] * arr.getDouble(i).toFloat()
                bestDot >= 0.84f
            }
        } catch (_: Throwable) { false }
    }

    @SuppressLint("MissingPermission")
    fun enrollFromMic(): Pair<Boolean, String> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            return Pair(false, "Mic permission chahiye!")
        return try {
            val minIn = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = AudioRecord(MediaRecorder.AudioSource.MIC, 16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minIn * 2, 4096))
            rec.startRecording()
            val buf = ByteArray(4096)
            val pitches = mutableListOf<Float>()
            val samplesArr = JSONArray()
            val endMs = System.currentTimeMillis() + 3800L
            while (System.currentTimeMillis() < endMs) {
                val r = rec.read(buf, 0, buf.size)
                if (r >= 2048 && rmsEnergy(buf, r) > 0.020f) {
                    extractFeatures(buf.copyOf(r))?.let { (p, v) ->
                        if (p > 0f) pitches.add(p)
                        if (samplesArr.length() < 14) {
                            val ja = JSONArray()
                            for (f in v) ja.put(f.toDouble())
                            samplesArr.put(ja)
                        }
                    }
                }
            }
            rec.stop(); rec.release()
            if (samplesArr.length() < 3) return Pair(false, "Aawaz saaf nahi aayi, kareeb se 3 sec bolein!")
            val medPitch = if (pitches.isNotEmpty()) pitches.sorted()[pitches.size / 2] else -1f
            val saved = JSONObject().put("pitch", medPitch.toDouble()).put("samples", samplesArr).toString()
            prefs.edit().putString("profile", saved).apply()
            Pair(true, "Usama ki voice strictly lock ho gayi! Ab Maya sirf aapki aawaz sunegi.")
        } catch (e: Throwable) { Pair(false, "Voice enroll error: ${e.message}") }
    }
}
