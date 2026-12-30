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

        // 1. Pitch F0 (80Hz - 340Hz) via autocorrelation
        val start = (n - 512) / 2
        var bestLag = -1; var bestCorr = 0.32f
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

        // 2. 16-Band Log-Spectral Profile (120Hz - 3800Hz)
        val vec = FloatArray(16)
        val win = 256
        var mean = 0f
        for (b in 0 until 16) {
            val freq = 120.0 * (3800.0 / 120.0).pow(b / 15.0)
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
        mean /= 16f
        var norm = 0f
        for (b in 0 until 16) { vec[b] -= mean; norm += vec[b] * vec[b] }
        val denom = sqrt(norm).coerceAtLeast(1e-5f)
        for (b in 0 until 16) vec[b] /= denom
        return Pair(pitch, vec)
    }

    fun verify(bytes: ByteArray): Boolean {
        val raw = prefs.getString("profile", null) ?: return true
        val feat = extractFeatures(bytes) ?: return false
        return try {
            val obj = JSONObject(raw)
            val refPitch = obj.optDouble("pitch", -1.0).toFloat()
            val arr = obj.getJSONArray("vec")
            var dot = 0f
            for (i in 0 until minOf(16, arr.length())) dot += feat.second[i] * arr.getDouble(i).toFloat()
            val pitchOk = (feat.first < 0f || refPitch < 0f || abs(feat.first - refPitch) <= 85f)
            dot >= 0.78f && pitchOk
        } catch (_: Throwable) { true }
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
            val avgVec = FloatArray(16)
            var count = 0
            val endMs = System.currentTimeMillis() + 3600L
            while (System.currentTimeMillis() < endMs) {
                val r = rec.read(buf, 0, buf.size)
                if (r >= 2048 && rmsEnergy(buf, r) > 0.018f) {
                    extractFeatures(buf.copyOf(r))?.let { (p, v) ->
                        if (p > 0f) pitches.add(p)
                        for (i in 0 until 16) avgVec[i] += v[i]
                        count++
                    }
                }
            }
            rec.stop(); rec.release()
            if (count < 2) return Pair(false, "Aawaz saaf nahi aayi, dobara try karein!")
            var norm = 0f
            for (i in 0 until 16) { avgVec[i] /= count; norm += avgVec[i] * avgVec[i] }
            val denom = sqrt(norm).coerceAtLeast(1e-5f)
            val jArr = JSONArray()
            for (i in 0 until 16) jArr.put((avgVec[i] / denom).toDouble())
            val avgPitch = if (pitches.isNotEmpty()) pitches.average().toFloat() else -1f
            val saved = JSONObject().put("pitch", avgPitch.toDouble()).put("vec", jArr).toString()
            prefs.edit().putString("profile", saved).apply()
            Pair(true, "Usama ki aawaz save ho gayi! Ab Maya sirf aapki aawaz par active hogi.")
        } catch (e: Throwable) { Pair(false, "Voice enroll error: ${e.message}") }
    }
}
