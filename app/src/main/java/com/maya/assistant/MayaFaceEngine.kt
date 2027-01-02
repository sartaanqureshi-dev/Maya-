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
import kotlin.math.abs
import kotlin.math.sqrt

class MayaFaceEngine(
    private val context: Context,
    private val db: MayaDbHelper,
    private val onState: (state: String, smile: Float, frameB64: String?) -> Unit,
    private val onEnrolled: (Boolean, String) -> Unit,
    private val onGesture: (gesture: String) -> Unit = {},
    private val onSceneChanged: (frameB64: String) -> Unit = {}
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
    private var lifecycleOwner: LifecycleOwner? = null
    private var lastProcessMs = 0L
    private val isProcessing = AtomicBoolean(false)
    private var enrollRemaining = 0
    private val enrollSamples = mutableListOf<FloatArray>()
    private var lastEmittedState = "CAMERA_OFF"
    private var noFaceStreak = 0
    @Volatile private var camGen = 0

    private var prevSceneGrid: FloatArray? = null
    private var lastSceneEmitMs = 0L
    private var lastWaveMs = 0L
    private var lastHeadGestureMs = 0L
    private var lastSmileMs = 0L
    private var lastYaw = 0f
    private var yawFlipCount = 0
    private var lastPitch = 0f
    private var nodPrimed = false
    private var smileStreak = 0

    @Volatile var active = false
    @Volatile var useBackCamera = false
    @Volatile var gesturesEnabled = true
    @Volatile var latestB64: String? = null

    fun start(owner: LifecycleOwner) {
        lifecycleOwner = owner
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            onState("NO_PERMISSION", -1f, null); return
        }
        active = true
        bindCamera(owner)
    }

    fun switchCamera(back: Boolean): Boolean {
        useBackCamera = back
        camGen++
        latestB64 = null
        prevSceneGrid = null
        noFaceStreak = 0
        val owner = lifecycleOwner ?: return false
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return false
        active = true
        lastEmittedState = if (back) "BACK_CAM" else "NO_FACE"
        onState(lastEmittedState, -1f, null)
        ContextCompat.getMainExecutor(context).execute { bindCamera(owner) }
        return true
    }

    private fun bindCamera(owner: LifecycleOwner) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                provider = future.get()
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                val myGen = ++camGen
                analysis.setAnalyzer(executor) { proxy -> analyzeFrame(proxy, myGen) }
                val sel = if (useBackCamera) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
                provider?.unbindAll()
                provider?.bindToLifecycle(owner, sel, analysis)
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
        enrollRemaining = 5
    }

    private fun analyzeFrame(proxy: ImageProxy, frameGen: Int) {
        if (frameGen != camGen) { proxy.close(); return }
        val now = System.currentTimeMillis()
        val interval = if (gesturesEnabled) 450L else 900L
        if (!active || now - lastProcessMs < interval || !isProcessing.compareAndSet(false, true)) {
            proxy.close(); return
        }
        lastProcessMs = now
        try {
            val rawBmp = proxy.toBitmap()
            val rot = proxy.imageInfo.rotationDegrees.toFloat()
            val mat = Matrix().apply { postRotate(rot); if (!useBackCamera) postScale(-1f, 1f) }
            val bmp = Bitmap.createBitmap(rawBmp, 0, 0, rawBmp.width, rawBmp.height, mat, true)
            if (rawBmp != bmp) rawBmp.recycle()

            val small = Bitmap.createScaledBitmap(bmp, 640, (640f * bmp.height / bmp.width).toInt().coerceAtLeast(180), true)
            val baos = ByteArrayOutputStream()
            small.compress(Bitmap.CompressFormat.JPEG, 76, baos)
            val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            latestB64 = b64
            small.recycle()

            checkSceneAndWave(bmp, b64, now)

            detector.process(InputImage.fromBitmap(bmp, 0))
                .addOnSuccessListener { faces ->
                    if (useBackCamera) {
                        if (lastEmittedState != "BACK_CAM") { lastEmittedState = "BACK_CAM"; onState("BACK_CAM", -1f, b64) }
                    } else if (faces.isEmpty()) {
                        noFaceStreak++
                        smileStreak = 0; yawFlipCount = 0; nodPrimed = false
                        if (noFaceStreak >= 18 && lastEmittedState != "NO_FACE") {
                            lastEmittedState = "NO_FACE"; onState("NO_FACE", -1f, null)
                        }
                    } else {
                        noFaceStreak = 0
                        val face = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }!!
                        val vec = extractDescriptor(bmp, face)
                        val smile = face.smilingProbability ?: -1f

                        if (gesturesEnabled) detectFaceGestures(face, smile, now)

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

    private fun checkSceneAndWave(bmp: Bitmap, b64: String, now: Long) {
        val gridBmp = Bitmap.createScaledBitmap(bmp, 16, 16, true)
        val cur = FloatArray(256)
        for (i in 0 until 256) {
            val px = gridBmp.getPixel(i % 16, i / 16)
            cur[i] = 0.299f * Color.red(px) + 0.587f * Color.green(px) + 0.114f * Color.blue(px)
        }
        gridBmp.recycle()

        val prev = prevSceneGrid
        prevSceneGrid = cur
        if (prev == null) return

        var totalDiff = 0f
        var topMotion = 0f
        for (i in 0 until 256) {
            val d = abs(cur[i] - prev[i])
            totalDiff += d
            if (i < 96 && d > 28f) topMotion += 1f
        }
        val avgDiff = totalDiff / 256f

        if (avgDiff > 22f && now - lastSceneEmitMs > 22000L) {
            lastSceneEmitMs = now
            onSceneChanged(b64)
        }
        if (!useBackCamera && gesturesEnabled && topMotion >= 48f && avgDiff in 16f..42f && now - lastWaveMs > 4500L) {
            lastWaveMs = now
            onGesture("WAVE")
        }
    }

    private fun detectFaceGestures(face: Face, smile: Float, now: Long) {
        val yaw = face.headEulerAngleY
        val pitch = face.headEulerAngleX

        if ((lastYaw > 14f && yaw < -14f) || (lastYaw < -14f && yaw > 14f)) {
            yawFlipCount++
            if (yawFlipCount >= 1 && now - lastHeadGestureMs > 2800L) {
                lastHeadGestureMs = now; yawFlipCount = 0
                onGesture("HEAD_SHAKE")
            }
        } else if (abs(yaw) < 8f) {
            yawFlipCount = 0
        }
        lastYaw = yaw

        if (pitch < -12f) nodPrimed = true
        else if (nodPrimed && pitch > -3f && lastPitch < -8f && now - lastHeadGestureMs > 2800L) {
            nodPrimed = false; lastHeadGestureMs = now
            onGesture("HEAD_NOD")
        }
        lastPitch = pitch

        if (smile >= 0.85f) {
            smileStreak++
            if (smileStreak >= 3 && now - lastSmileMs > 12000L) {
                lastSmileMs = now; smileStreak = 0
                onGesture("SMILE")
            }
        } else {
            smileStreak = 0
        }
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
        val vec = FloatArray(270)
        val raw = FloatArray(256)
        for (i in 0 until 256) {
            val px = grid.getPixel(i % 16, i / 16)
            raw[i] = 0.299f * Color.red(px) + 0.587f * Color.green(px) + 0.114f * Color.blue(px)
        }
        grid.recycle()
        // 4x4 local-block contrast normalization (lighting invariant)
        for (by in 0 until 4) for (bx in 0 until 4) {
            var m = 0f
            for (dy in 0 until 4) for (dx in 0 until 4) m += raw[(by * 4 + dy) * 16 + (bx * 4 + dx)]
            m /= 16f
            var v = 0f
            for (dy in 0 until 4) for (dx in 0 until 4) { val d = raw[(by * 4 + dy) * 16 + (bx * 4 + dx)] - m; v += d * d }
            val sd = sqrt(v / 16f).coerceAtLeast(6f)
            for (dy in 0 until 4) for (dx in 0 until 4) {
                val idx = (by * 4 + dy) * 16 + (bx * 4 + dx)
                vec[idx] = (raw[idx] - m) / sd
            }
        }
        // Geometric facial landmark ratios
        val le = face.getLandmark(FaceLandmark.LEFT_EYE)?.position
        val re = face.getLandmark(FaceLandmark.RIGHT_EYE)?.position
        val nb = face.getLandmark(FaceLandmark.NOSE_BASE)?.position
        val ml = face.getLandmark(FaceLandmark.MOUTH_LEFT)?.position
        val mr = face.getLandmark(FaceLandmark.MOUTH_RIGHT)?.position
        val lc = face.getLandmark(FaceLandmark.LEFT_CHEEK)?.position
        val rc = face.getLandmark(FaceLandmark.RIGHT_CHEEK)?.position
        if (le != null && re != null) {
            val ed = sqrt((le.x - re.x) * (le.x - re.x) + (le.y - re.y) * (le.y - re.y)).coerceAtLeast(10f)
            fun d(a: PointF?, b: PointF?): Float = if (a == null || b == null) 0f else sqrt((a.x - b.x) * (a.x - b.x) + (a.y - b.y) * (a.y - b.y)) / ed
            val lm = floatArrayOf(d(le,nb), d(re,nb), d(ml,mr), d(nb,ml), d(nb,mr), d(le,ml), d(re,mr), d(lc,rc), d(lc,nb), d(rc,nb), d(le,lc), d(re,rc), (nb?.y?.minus((le.y+re.y)/2f) ?: 0f)/ed, (ml?.y?.minus(nb?.y ?: 0f) ?: 0f)/ed)
            for (k in lm.indices) vec[256 + k] = lm[k] * 1.4f
        }
        var norm = 0f
        for (f in vec) norm += f * f
        val denom = sqrt(norm).coerceAtLeast(1e-5f)
        for (i in vec.indices) vec[i] /= denom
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
                for (j in 0 until minOf(vec.size, inner.length())) dot += vec[j] * inner.getDouble(j).toFloat()
                if (dot > best) best = dot
            }
            if (best >= 0.74f) "OWNER_USAMA" else "UNKNOWN_FACE"
        } catch (_: Throwable) { "FACE_UNENROLLED" }
    }
}
