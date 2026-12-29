package com.maya.assistant

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.*
import android.util.Base64
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.*
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

class MayaFaceEngine(
    private val context: Context,
    private val db: MayaDbHelper,
    private val onState: (state: String, smile: Float, frameB64: String?) -> Unit,
    private val onEnrolled: (Boolean, String) -> Unit
) {
    private val executor = Executors.newSingleThreadExecutor()
    private val detector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
            .build()
    )
    private var provider: ProcessCameraProvider? = null
    private var lastProcessMs = 0L
    private var isProcessing = AtomicBoolean(false)
    private var enrollRemaining = 0
    private val enrollSamples = mutableListOf<FloatArray>()
    private var lastEmittedState = "CAMERA_OFF"
    private var noFaceStreak = 0
    @Volatile var active = false
    @Volatile var latestB64: String? = null

    fun start(owner: LifecycleOwner) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            onState("NO_PERMISSION", -1f, null); return
        }
        active = true
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                provider = future.get()
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(executor) { proxy -> analyzeFrame(proxy) }
                provider?.unbindAll()
                provider?.bindToLifecycle(owner, CameraSelector.DEFAULT_FRONT_CAMERA, analysis)
            } catch (_: Throwable) { onState("CAMERA_ERROR", -1f, null) }
        }, ContextCompat.getMainExecutor(context))
    }

    fun stop() {
        active = false
        try { provider?.unbindAll() } catch (_: Throwable) {}
        if (lastEmittedState != "CAMERA_OFF") { lastEmittedState = "CAMERA_OFF"; onState("CAMERA_OFF", -1f, null) }
    }

    fun startEnrollment() {
        enrollSamples.clear()
        enrollRemaining = 3
    }

    private fun analyzeFrame(proxy: ImageProxy) {
        val now = System.currentTimeMillis()
        if (!active || now - lastProcessMs < 900 || !isProcessing.compareAndSet(false, true)) {
            proxy.close(); return
        }
        lastProcessMs = now
        try {
            val rawBmp = proxy.toBitmap()
            val rot = proxy.imageInfo.rotationDegrees.toFloat()
            val mat = Matrix().apply { postRotate(rot); postScale(-1f, 1f) }
            val bmp = Bitmap.createBitmap(rawBmp, 0, 0, rawBmp.width, rawBmp.height, mat, true)
            if (rawBmp != bmp) rawBmp.recycle()

            val small = Bitmap.createScaledBitmap(bmp, 320, (320f * bmp.height / bmp.width).toInt().coerceAtLeast(180), true)
            val baos = ByteArrayOutputStream()
            small.compress(Bitmap.CompressFormat.JPEG, 78, baos)
            val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            latestB64 = b64
            small.recycle()

            detector.process(InputImage.fromBitmap(bmp, 0))
                .addOnSuccessListener { faces ->
                    if (faces.isEmpty()) {
                        noFaceStreak++
                        if (noFaceStreak >= 3 && lastEmittedState != "NO_FACE") {
                            lastEmittedState = "NO_FACE"; onState("NO_FACE", -1f, null)
                        }
                    } else {
                        noFaceStreak = 0
                        val face = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }!!
                        val vec = extractDescriptor(bmp, face)
                        val smile = face.smilingProbability ?: -1f
                        if (enrollRemaining > 0 && vec != null) {
                            enrollSamples.add(vec); enrollRemaining--
                            if (enrollRemaining == 0) {
                                saveEnrolledSamples()
                                lastEmittedState = "OWNER_USAMA"
                                onState("OWNER_USAMA", smile, b64)
                                onEnrolled(true, "Usama ka chehra safely device par enroll ho gaya!")
                            }
                        } else {
                            val newState = verifyDescriptor(vec)
                            if (newState != lastEmittedState) {
                                lastEmittedState = newState
                                onState(newState, smile, b64)
                            }
                        }
                    }
                    bmp.recycle(); isProcessing.set(false)
                }
                .addOnFailureListener { bmp.recycle(); isProcessing.set(false) }
        } catch (_: Throwable) { isProcessing.set(false) } finally { proxy.close() }
    }

    private fun extractDescriptor(bmp: Bitmap, face: Face): FloatArray? {
        val box = face.boundingBox
        val x = box.left.coerceIn(0, bmp.width - 2)
        val y = box.top.coerceIn(0, bmp.height - 2)
        val w = box.width().coerceIn(2, bmp.width - x)
        val h = box.height().coerceIn(2, bmp.height - y)
        val crop = Bitmap.createBitmap(bmp, x, y, w, h)
        val grid = Bitmap.createScaledBitmap(crop, 16, 16, true)
        crop.recycle()
        val vec = FloatArray(256)
        var sum = 0f
        for (i in 0 until 256) {
            val px = grid.getPixel(i % 16, i / 16)
            val gray = 0.299f * Color.red(px) + 0.587f * Color.green(px) + 0.114f * Color.blue(px)
            vec[i] = gray; sum += gray
        }
        grid.recycle()
        val mean = sum / 256f
        var norm = 0f
        for (i in 0 until 256) { vec[i] -= mean; norm += vec[i] * vec[i] }
        val denom = sqrt(norm).coerceAtLeast(1e-5f)
        for (i in 0 until 256) vec[i] /= denom
        return vec
    }

    private fun saveEnrolledSamples() {
        val outer = JSONArray()
        for (v in enrollSamples) {
            val inner = JSONArray()
            for (f in v) inner.put(f.toDouble())
            outer.put(inner)
        }
        db.saveFaceProfile("Usama", outer.toString())
    }

    private fun verifyDescriptor(vec: FloatArray?): String {
        val jsonStr = db.getFaceVectorsJson() ?: return "FACE_UNENROLLED"
        if (vec == null) return "FACE_UNENROLLED"
        return try {
            val outer = JSONArray(jsonStr)
            var best = -1f
            for (i in 0 until outer.length()) {
                val inner = outer.getJSONArray(i)
                var dot = 0f
                for (j in 0 until minOf(256, inner.length())) dot += vec[j] * inner.getDouble(j).toFloat()
                if (dot > best) best = dot
            }
            if (best >= 0.78f) "OWNER_USAMA" else "UNKNOWN_FACE"
        } catch (_: Throwable) { "FACE_UNENROLLED" }
    }
}
