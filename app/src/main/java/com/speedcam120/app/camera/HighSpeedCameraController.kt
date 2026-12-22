package com.speedcam120.app.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.Image
import android.media.ImageReader
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Range
import android.util.Size
import android.view.Surface
import com.speedcam120.app.model.CameraModeInfo
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Camera2 High-Speed controller targeting ZERO-DROP 240fps / 120fps analysis.
 *
 * Strategy order per HS-capable rear lens (prioritizing 240fps -> 120fps):
 *  1) HS-YUV1: Single ImageReader(YUV_420_888, maxImages=32) + acquireNextImage() drain loop.
 *     Bypasses SurfaceTexture's 60Hz frame-drop ceiling completely!
 *     Draws live 15fps grayscale preview to TextureView locally via lockCanvas (no XML changes).
 *  2) HS-YUV2: Dual [preview, ImageReader(YUV_420_888)] + acquireNextImage().
 *  3) HS-GL1: Proven single SurfaceTexture GL path (96x54 luma Pbuffer, swapInterval=0).
 *  4) STD: Guaranteed fresh standard fallback (60fps -> 30fps).
 */
class HighSpeedCameraController(
    private val context: Context,
    private val onFrameAvailable: (Image) -> Unit,
    private val onFpsUpdated: (measuredFps: Int) -> Unit,
    private val onModeInfoReady: (CameraModeInfo) -> Unit,
    private val onSensorOrientation: (degrees: Int) -> Unit,
    private val onError: (message: String) -> Unit
) {

    var onLumaFrameAvailable: ((luma: ByteArray, width: Int, height: Int, timestampNs: Long) -> Unit)? = null

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    @Volatile
    private var sessionGeneration: Int = 0

    @Volatile
    private var isOpening: Boolean = false

    @Volatile
    private var isClosing: Boolean = false

    @Volatile
    private var isDeviceDead: Boolean = false

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var activeSurfaceTexture: SurfaceTexture? = null

    // CPU grayscale preview resources for HS-YUV1 (~15fps via lockCanvas)
    private val cpuPreviewW = 160
    private val cpuPreviewH = 90
    private val cpuPreviewPixels = IntArray(cpuPreviewW * cpuPreviewH)
    private val cpuPreviewBitmap: Bitmap =
        Bitmap.createBitmap(cpuPreviewW, cpuPreviewH, Bitmap.Config.ARGB_8888)
    private val cpuPreviewDstRect = Rect()

    // EGL14 / GLES20 resources for single-surface HS fallback mode (GL1)
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglPbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var eglPreviewSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var glGrayProgram: Int = 0
    private var glColorProgram: Int = 0
    private var oesTextureId: Int = 0
    private var glInputTexture: SurfaceTexture? = null
    private var glInputSurface: Surface? = null

    private var grayPosLoc: Int = -1
    private var grayTexLoc: Int = -1
    private var colorPosLoc: Int = -1
    private var colorTexLoc: Int = -1
    private var colorMatLoc: Int = -1

    private val stMatrix = FloatArray(16)
    private val queryDim = IntArray(1)

    private val glWidth = 96
    private val glHeight = 54
    private val glReadBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(glWidth * glHeight * 4).order(ByteOrder.nativeOrder())
    private val glLumaBytes = ByteArray(glWidth * glHeight)
    private var lastPreviewSwapMs: Long = 0L

    private var rankedRearCandidates: List<RearCameraCandidate> = emptyList()
    private var attemptQueue: List<Attempt> = emptyList()
    private var attemptCursor: Int = 0
    private var eglFailedPermanentlyForRun: Boolean = false

    private var activeCameraId: String? = null
    private var activeSize: Size = Size(1280, 720)
    private var activeRange: Range<Int> = Range(30, 30)
    private var supportedHighSpeedSummary: String = "없음"
    private var supportedStandardSummary: String = "30fps"
    private val diagnosticLog = mutableListOf<String>()
    private var currentModeLabel: String = ""
    private var lastIsHighSpeed: Boolean = false
    private var lastBurstSize: Int = 0

    // Analyzed / Sensor-timestamp FPS tracking
    private var frameCounter = 0
    private var fpsWindowStartMs = 0L
    private var lastSensorTimestampNs = 0L
    private var sensorDtSumNs = 0L
    private var sensorDtCount = 0
    private var lastReportedSensorFps = 0

    // Hardware CaptureCallback telemetry (true sensor rate & exposure)
    private var lastHwTimestampNs = 0L
    private var hwDtSumNs = 0L
    private var hwDtCount = 0
    private var lastReportedHwFps = 0
    private var lastExposureNs = 0L

    // GL pass duration tracking
    private var glTimeSumNs = 0L
    private var glTimeCount = 0
    private var lastReportedGlMs = 0.0

    private var lastDiagEmitMs = 0L

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            if (exp != null && exp > 0L) {
                lastExposureNs = exp
            }
            if (lastHwTimestampNs != 0L && ts > lastHwTimestampNs) {
                val dtNs = ts - lastHwTimestampNs
                if (dtNs in 1_000_000L..500_000_000L) {
                    hwDtSumNs += dtNs
                    hwDtCount++
                }
            }
            lastHwTimestampNs = ts
        }
    }

    private enum class SessionMode { YUV1, YUV2, GL1, STD }

    private data class RearCameraCandidate(
        val cameraId: String,
        val hasConstrainedHsCap: Boolean,
        val hasManualSensorCap: Boolean,
        val sensitivityRange: Range<Int>?,
        val maxHsFps: Int,
        val has720pHs: Boolean,
        val hsRanges: List<Range<Int>>,
        val stdRanges: List<Range<Int>>,
        val map: StreamConfigurationMap,
        val sensorOrientation: Int,
        val summaryLabel: String
    )

    private data class Attempt(
        val candidate: RearCameraCandidate,
        val size: Size,
        val range: Range<Int>,
        val mode: SessionMode
    )

    fun startBackgroundThread() {
        if (backgroundThread != null) return
        backgroundThread = HandlerThread("SpeedCamFrameThread").also {
            it.start()
            backgroundHandler = Handler(it.looper)
        }
    }

    fun stopBackgroundThread() {
        backgroundThread?.quitSafely()
        try {
            backgroundThread?.join(500)
        } catch (_: InterruptedException) {
        }
        backgroundThread = null
        backgroundHandler = null
    }

    fun openCamera(surfaceTexture: SurfaceTexture) {
        startBackgroundThread()

        if (!isClosing && activeSurfaceTexture === surfaceTexture && (isOpening || cameraDevice != null)) {
            return
        }

        val gen = ++sessionGeneration
        isClosing = false
        isOpening = false
        isDeviceDead = false
        eglFailedPermanentlyForRun = false
        activeSurfaceTexture = surfaceTexture
        diagnosticLog.clear()
        attemptCursor = 0
        resetFpsStats()

        closeCurrentCameraOnly()

        rankedRearCandidates = scanRearCameras()
        if (rankedRearCandidates.isEmpty()) {
            onError("후면 카메라를 찾을 수 없습니다.")
            return
        }

        supportedHighSpeedSummary = rankedRearCandidates.joinToString(" ") { it.summaryLabel }
        attemptQueue = buildFullAttemptQueue(rankedRearCandidates)

        val handler = backgroundHandler ?: return
        handler.post {
            if (gen == sessionGeneration && !isClosing) {
                startAttemptAtCursor(gen, surfaceTexture)
            }
        }
    }

    fun closeCamera() {
        isClosing = true
        isOpening = false
        isDeviceDead = true
        sessionGeneration++
        backgroundHandler?.removeCallbacksAndMessages(null)
        closeCurrentCameraOnly()
        activeSurfaceTexture = null
    }

    private fun closeCurrentCameraOnly() {
        try { captureSession?.stopRepeating() } catch (_: Exception) {}
        try { captureSession?.close() } catch (_: Exception) {}
        captureSession = null

        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraDevice = null

        releaseSessionSurfaces()
    }

    private fun releaseSessionSurfaces() {
        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null
        try { previewSurface?.release() } catch (_: Exception) {}
        previewSurface = null
        releaseGlResources()
    }

    private fun resetFpsStats() {
        frameCounter = 0
        fpsWindowStartMs = 0L
        lastSensorTimestampNs = 0L
        sensorDtSumNs = 0L
        sensorDtCount = 0
        lastReportedSensorFps = 0
        lastHwTimestampNs = 0L
        hwDtSumNs = 0L
        hwDtCount = 0
        lastReportedHwFps = 0
        lastExposureNs = 0L
        glTimeSumNs = 0L
        glTimeCount = 0
        lastReportedGlMs = 0.0
        lastPreviewSwapMs = 0L
        lastBurstSize = 0
        lastDiagEmitMs = 0L
    }

    private fun scanRearCameras(): List<RearCameraCandidate> {
        val list = mutableListOf<RearCameraCandidate>()
        val cameraIds = try {
            cameraManager.cameraIdList
        } catch (_: Exception) {
            return emptyList()
        }

        for (id in cameraIds) {
            try {
                val chars = cameraManager.getCameraCharacteristics(id)
                if (chars.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) {
                    continue
                }
                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
                val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
                val hasHsCap = caps.contains(
                    CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO
                )
                val hasManualCap = caps.contains(
                    CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR
                )
                val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)

                val hsRanges = safeGetHighSpeedRanges(map)
                val maxHsFps = hsRanges.maxOfOrNull { it.upper } ?: 0
                val has720pHs = hsRanges.any { range ->
                    range.upper >= 120 && try {
                        map.getHighSpeedVideoSizesFor(range)?.any { it.width == 1280 && it.height == 720 } == true
                    } catch (_: Exception) {
                        false
                    }
                }

                val stdRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                    ?.toList() ?: emptyList()

                val fpsSummary = if (hsRanges.isEmpty() || maxHsFps < 120) {
                    "id$id:미지원"
                } else {
                    val fpsText = hsRanges
                        .map { it.upper }
                        .filter { it >= 60 }
                        .distinct()
                        .sortedDescending()
                        .joinToString("/") { "$it" }
                    "id$id:${fpsText}fps"
                }

                list.add(
                    RearCameraCandidate(
                        cameraId = id,
                        hasConstrainedHsCap = hasHsCap,
                        hasManualSensorCap = hasManualCap,
                        sensitivityRange = isoRange,
                        maxHsFps = maxHsFps,
                        has720pHs = has720pHs,
                        hsRanges = hsRanges,
                        stdRanges = stdRanges,
                        map = map,
                        sensorOrientation = sensorOrientation,
                        summaryLabel = fpsSummary
                    )
                )
            } catch (_: Exception) {
            }
        }

        return list.sortedWith(
            compareByDescending<RearCameraCandidate> { it.hasConstrainedHsCap && it.maxHsFps >= 120 }
                .thenByDescending { it.maxHsFps }
                .thenByDescending { it.has720pHs }
        )
    }

    private fun buildFullAttemptQueue(candidates: List<RearCameraCandidate>): List<Attempt> {
        val queue = mutableListOf<Attempt>()
        val seenKeys = linkedSetOf<String>()

        fun addUnique(candidate: RearCameraCandidate, size: Size, range: Range<Int>, mode: SessionMode) {
            val key = "${candidate.cameraId}|${size.width}x${size.height}|${range.lower}-${range.upper}|$mode"
            if (seenKeys.add(key)) {
                queue.add(Attempt(candidate, size, range, mode))
            }
        }

        for (candidate in candidates) {
            if (candidate.maxHsFps < 120) continue
            val hsPairs = collectOrderedHsPairs(candidate)

            // 1) Try HS-YUV1 FIRST (zero-drop single ImageReader + acquireNextImage)
            for ((size, range) in hsPairs.take(2)) {
                addUnique(candidate, size, range, SessionMode.YUV1)
            }
            // 2) Try HS-YUV2 SECOND (dual preview + ImageReader)
            for ((size, range) in hsPairs.take(1)) {
                addUnique(candidate, size, range, SessionMode.YUV2)
            }
            // 3) Proven working HS-GL1 fallback (240fps -> 120fps)
            if (onLumaFrameAvailable != null) {
                for ((size, range) in hsPairs.take(3)) {
                    addUnique(candidate, size, range, SessionMode.GL1)
                }
            }
        }

        val primary = candidates.first()
        val (stdSize, stdRange) = chooseBestStandardMode(primary.map, primary.stdRanges)
        addUnique(primary, stdSize, stdRange, SessionMode.STD)
        return queue
    }

    private fun collectOrderedHsPairs(candidate: RearCameraCandidate): List<Pair<Size, Range<Int>>> {
        val fixed120 = candidate.hsRanges.filter { it.lower == 120 && it.upper == 120 }
        val fixed240 = candidate.hsRanges.filter { it.lower == 240 && it.upper == 240 }
        val var120 = candidate.hsRanges.filter { it.upper == 120 && it.lower != 120 }.sortedByDescending { it.lower }
        val var240 = candidate.hsRanges.filter { it.upper >= 240 && it.lower != 240 }.sortedByDescending { it.lower }

        val orderedRanges = (fixed240 + var240 + fixed120 + var120).distinctBy { "${it.lower}-${it.upper}" }
        val result = mutableListOf<Pair<Size, Range<Int>>>()
        val seenSizeRange = linkedSetOf<String>()

        fun addPair(size: Size, range: Range<Int>) {
            val k = "${size.width}x${size.height}@${range.lower}-${range.upper}"
            if (seenSizeRange.add(k)) {
                result.add(size to range)
            }
        }

        for (r in fixed240) {
            safeGetHsSizes(candidate.map, r)
                .firstOrNull { it.width == 1280 && it.height == 720 }
                ?.let { addPair(it, r) }
        }
        for (r in fixed240) {
            safeGetHsSizes(candidate.map, r)
                .filter { it.width * it.height <= 1280 * 720 }
                .sortedBy { it.width * it.height }
                .forEach { addPair(it, r) }
        }
        for (r in fixed120) {
            safeGetHsSizes(candidate.map, r)
                .firstOrNull { it.width == 1280 && it.height == 720 }
                ?.let { addPair(it, r) }
        }
        for (r in orderedRanges) {
            safeGetHsSizes(candidate.map, r)
                .filter { it.width * it.height <= 1280 * 720 }
                .sortedBy { it.width * it.height }
                .forEach { addPair(it, r) }
        }
        if (result.isEmpty()) {
            for (r in orderedRanges) {
                safeGetHsSizes(candidate.map, r)
                    .minByOrNull { it.width * it.height }
                    ?.let { addPair(it, r) }
            }
        }
        return result
    }

    private fun startAttemptAtCursor(gen: Int, surfaceTexture: SurfaceTexture) {
        if (gen != sessionGeneration || isClosing) return

        while (attemptCursor < attemptQueue.size) {
            val candidateAttempt = attemptQueue[attemptCursor]
            if (candidateAttempt.mode == SessionMode.GL1 && eglFailedPermanentlyForRun) {
                attemptCursor++
                continue
            }
            break
        }

        val attempt = attemptQueue.getOrNull(attemptCursor) ?: run {
            onError("사용 가능한 카메라 세션을 시작할 수 없습니다.")
            return
        }

        activeCameraId = attempt.candidate.cameraId
        activeSize = attempt.size
        activeRange = attempt.range
        resetFpsStats()
        onSensorOrientation(attempt.candidate.sensorOrientation)
        supportedStandardSummary = attempt.candidate.stdRanges
            .map { it.upper }
            .distinct()
            .sortedDescending()
            .joinToString("/") { "$it" } + "fps"

        val existingCamera = cameraDevice
        val canReuseCamera = existingCamera != null &&
            !isDeviceDead &&
            existingCamera.id == attempt.candidate.cameraId

        if (canReuseCamera && existingCamera != null) {
            configureAttemptOnCamera(gen, existingCamera, surfaceTexture, attempt)
        } else {
            closeCurrentCameraOnly()
            openCameraFreshForAttempt(gen, surfaceTexture, attempt)
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCameraFreshForAttempt(
        gen: Int,
        surfaceTexture: SurfaceTexture,
        attempt: Attempt
    ) {
        if (gen != sessionGeneration || isClosing || isOpening) return
        val handler = backgroundHandler ?: return
        isOpening = true
        isDeviceDead = false

        try {
            cameraManager.openCamera(attempt.candidate.cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    isOpening = false
                    if (gen != sessionGeneration || isClosing) {
                        try { camera.close() } catch (_: Exception) {}
                        return
                    }
                    cameraDevice = camera
                    isDeviceDead = false
                    configureAttemptOnCamera(gen, camera, surfaceTexture, attempt)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    isOpening = false
                    try { camera.close() } catch (_: Exception) {}
                    if (gen != sessionGeneration || isClosing) return
                    if (cameraDevice === camera) cameraDevice = null
                    isDeviceDead = true
                    logAttemptFailure(attempt, "DISCONNECTED")
                    advanceAfterFailure(gen, surfaceTexture, needFreshReopen = true)
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    isOpening = false
                    try { camera.close() } catch (_: Exception) {}
                    if (gen != sessionGeneration || isClosing) return
                    if (cameraDevice === camera) cameraDevice = null
                    isDeviceDead = true
                    logAttemptFailure(attempt, "openErr($error)")
                    advanceAfterFailure(gen, surfaceTexture, needFreshReopen = true)
                }
            }, handler)
        } catch (e: Exception) {
            isOpening = false
            isDeviceDead = true
            logAttemptFailure(attempt, shortErr(e))
            advanceAfterFailure(gen, surfaceTexture, needFreshReopen = true)
        }
    }

    private fun configureAttemptOnCamera(
        gen: Int,
        camera: CameraDevice,
        surfaceTexture: SurfaceTexture,
        attempt: Attempt
    ) {
        if (gen != sessionGeneration || isClosing) return
        if (cameraDevice !== camera || isDeviceDead) {
            advanceAfterFailure(gen, surfaceTexture, needFreshReopen = true)
            return
        }

        when (attempt.mode) {
            SessionMode.YUV1 -> tryYuvHighSpeedSession(gen, camera, surfaceTexture, attempt, singleSurface = true)
            SessionMode.YUV2 -> tryYuvHighSpeedSession(gen, camera, surfaceTexture, attempt, singleSurface = false)
            SessionMode.GL1 -> trySingleGlHighSpeedSession(gen, camera, surfaceTexture, attempt)
            SessionMode.STD -> startStandardSession(gen, camera, surfaceTexture, attempt)
        }
    }

    private fun advanceAfterFailure(
        gen: Int,
        surfaceTexture: SurfaceTexture,
        needFreshReopen: Boolean
    ) {
        if (gen != sessionGeneration || isClosing) return
        val handler = backgroundHandler ?: return

        val failedAttempt = attemptQueue.getOrNull(attemptCursor)
        attemptCursor++

        if (needFreshReopen) {
            isDeviceDead = true
            closeCurrentCameraOnly()
            handler.postDelayed({
                if (gen == sessionGeneration && !isClosing) {
                    startAttemptAtCursor(gen, surfaceTexture)
                }
            }, 250L)
        } else {
            releaseSessionSurfaces()
            val nextAttempt = attemptQueue.getOrNull(attemptCursor)
            val switchingLens = failedAttempt != null && nextAttempt != null &&
                failedAttempt.candidate.cameraId != nextAttempt.candidate.cameraId
            if (switchingLens) {
                closeCurrentCameraOnly()
                handler.postDelayed({
                    if (gen == sessionGeneration && !isClosing) {
                        startAttemptAtCursor(gen, surfaceTexture)
                    }
                }, 250L)
            } else {
                handler.post {
                    if (gen == sessionGeneration && !isClosing) {
                        startAttemptAtCursor(gen, surfaceTexture)
                    }
                }
            }
        }
    }

    private fun applyHighSpeedRequestTuning(
        builder: CaptureRequest.Builder,
        candidate: RearCameraCandidate,
        range: Range<Int>
    ) {
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)

        try {
            builder.set(
                CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,
                CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_OFF
            )
        } catch (_: Exception) {
        }
        try {
            builder.set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            )
        } catch (_: Exception) {
        }
        try {
            builder.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
            )
        } catch (_: Exception) {
        }

        if (candidate.hasManualSensorCap) {
            try {
                val is240 = range.upper >= 240
                val frameDurationNs = if (is240) 4_166_666L else 8_333_333L
                val exposureNs = if (is240) 3_500_000L else 4_000_000L
                val targetIso = if (is240) 1600 else 800
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                builder.set(CaptureRequest.SENSOR_FRAME_DURATION, frameDurationNs)
                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureNs)
                val isoRange = candidate.sensitivityRange
                if (isoRange != null) {
                    builder.set(
                        CaptureRequest.SENSOR_SENSITIVITY,
                        targetIso.coerceIn(isoRange.lower, isoRange.upper)
                    )
                }
            } catch (_: Exception) {
                try {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                } catch (_: Exception) {
                }
            }
        } else {
            try {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            } catch (_: Exception) {
            }
        }
    }

    private fun createYuvImageReader(width: Int, height: Int, preferredMaxImages: Int): ImageReader {
        return try {
            ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, preferredMaxImages)
        } catch (_: Exception) {
            ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, 16)
        }
    }

    /**
     * HS-YUV1 (singleSurface=true): ONLY [reader.surface] passed to CameraConstrainedHighSpeedCaptureSession.
     *   Draws live 15fps grayscale preview locally onto Surface(surfaceTexture) via lockCanvas().
     * HS-YUV2 (singleSurface=false): Dual [preview, reader.surface].
     * Both use acquireNextImage() in a bounded drain loop so NO frames are skipped!
     */
    private fun tryYuvHighSpeedSession(
        gen: Int,
        camera: CameraDevice,
        surfaceTexture: SurfaceTexture,
        attempt: Attempt,
        singleSurface: Boolean
    ) {
        val handler = backgroundHandler ?: return
        releaseSessionSurfaces()

        try {
            surfaceTexture.setDefaultBufferSize(cpuPreviewW, cpuPreviewH)
            val preview = Surface(surfaceTexture)
            previewSurface = preview

            val maxImgs = if (singleSurface) 32 else 24
            val reader = createYuvImageReader(attempt.size.width, attempt.size.height, maxImgs)
            reader.setOnImageAvailableListener({ ir ->
                var drained = 0
                while (drained < 16) {
                    val image = try {
                        ir.acquireNextImage()
                    } catch (_: Exception) {
                        null
                    } ?: break
                    drained++
                    try {
                        trackFps(image.timestamp)
                        onFrameAvailable(image)
                        if (singleSurface) {
                            maybeDrawCpuPreview(image, preview)
                        }
                    } finally {
                        image.close()
                    }
                }
            }, handler)
            imageReader = reader

            val surfaces = if (singleSurface) listOf(reader.surface) else listOf(preview, reader.surface)
            val modeName = if (singleSurface) "HS-YUV1" else "HS-YUV2"

            @Suppress("DEPRECATION")
            camera.createConstrainedHighSpeedCaptureSession(
                surfaces,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (gen != sessionGeneration || isClosing || cameraDevice !== camera || isDeviceDead) {
                            try { session.close() } catch (_: Exception) {}
                            return
                        }
                        captureSession = session
                        val hsSession = session as? CameraConstrainedHighSpeedCaptureSession
                        if (hsSession == null) {
                            logAttemptFailure(attempt, "notHS")
                            advanceAfterFailure(gen, surfaceTexture, needFreshReopen = false)
                            return
                        }
                        try {
                            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                if (!singleSurface) addTarget(preview)
                                addTarget(reader.surface)
                                applyHighSpeedRequestTuning(this, attempt.candidate, attempt.range)
                            }
                            val requestList = hsSession.createHighSpeedRequestList(builder.build())
                            lastBurstSize = requestList.size
                            hsSession.setRepeatingBurst(requestList, captureCallback, handler)
                            currentModeLabel = "id${attempt.candidate.cameraId} $modeName"
                            lastIsHighSpeed = true
                            emitModeInfo(isHighSpeed = true)
                        } catch (e: Exception) {
                            logAttemptFailure(attempt, shortErr(e))
                            advanceAfterFailure(gen, surfaceTexture, needFreshReopen = isDeadDeviceError(e))
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        if (gen != sessionGeneration || isClosing) return
                        logAttemptFailure(attempt, "cfgFail")
                        advanceAfterFailure(gen, surfaceTexture, needFreshReopen = false)
                    }
                },
                handler
            )
        } catch (e: Exception) {
            logAttemptFailure(attempt, shortErr(e))
            advanceAfterFailure(gen, surfaceTexture, needFreshReopen = isDeadDeviceError(e))
        }
    }

    private fun maybeDrawCpuPreview(image: Image, surface: Surface) {
        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs - lastPreviewSwapMs < 66L) return
        if (!surface.isValid) return
        lastPreviewSwapMs = nowMs

        try {
            val plane = image.planes[0]
            val buf = plane.buffer
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val srcW = image.width
            val srcH = image.height
            val limit = buf.limit()

            var dstIdx = 0
            for (dy in 0 until cpuPreviewH) {
                val sy = (dy * srcH) / cpuPreviewH
                val rowOff = sy * rowStride
                for (dx in 0 until cpuPreviewW) {
                    val sx = (dx * srcW) / cpuPreviewW
                    val off = rowOff + sx * pixelStride
                    val y = if (off in 0 until limit) buf.get(off).toInt() and 0xFF else 0
                    cpuPreviewPixels[dstIdx++] = -0x1000000 or (y shl 16) or (y shl 8) or y
                }
            }
            cpuPreviewBitmap.setPixels(
                cpuPreviewPixels,
                0,
                cpuPreviewW,
                0,
                0,
                cpuPreviewW,
                cpuPreviewH
            )

            val canvas = surface.lockCanvas(null) ?: return
            try {
                cpuPreviewDstRect.set(0, 0, canvas.width, canvas.height)
                canvas.drawBitmap(cpuPreviewBitmap, null, cpuPreviewDstRect, null)
            } finally {
                surface.unlockCanvasAndPost(canvas)
            }
        } catch (_: Exception) {
        }
    }

    private fun trySingleGlHighSpeedSession(
        gen: Int,
        camera: CameraDevice,
        previewTexture: SurfaceTexture,
        attempt: Attempt
    ) {
        val handler = backgroundHandler ?: return
        releaseSessionSurfaces()

        try {
            val preview = Surface(previewTexture)
            previewSurface = preview

            if (!initEglAndShaders(preview)) {
                eglFailedPermanentlyForRun = true
                logAttemptFailure(attempt, "eglInitFail")
                advanceAfterFailure(gen, previewTexture, needFreshReopen = false)
                return
            }

            val inputTex = SurfaceTexture(oesTextureId).apply {
                setDefaultBufferSize(attempt.size.width, attempt.size.height)
                setOnFrameAvailableListener({ st -> processGlFrame(st) }, handler)
            }
            glInputTexture = inputTex
            val analysisSurface = Surface(inputTex)
            glInputSurface = analysisSurface

            @Suppress("DEPRECATION")
            camera.createConstrainedHighSpeedCaptureSession(
                listOf(analysisSurface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (gen != sessionGeneration || isClosing || cameraDevice !== camera || isDeviceDead) {
                            try { session.close() } catch (_: Exception) {}
                            return
                        }
                        captureSession = session
                        val hsSession = session as? CameraConstrainedHighSpeedCaptureSession
                        if (hsSession == null) {
                            logAttemptFailure(attempt, "notHS")
                            advanceAfterFailure(gen, previewTexture, needFreshReopen = false)
                            return
                        }
                        try {
                            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                addTarget(analysisSurface)
                                applyHighSpeedRequestTuning(this, attempt.candidate, attempt.range)
                            }
                            val requestList = hsSession.createHighSpeedRequestList(builder.build())
                            lastBurstSize = requestList.size
                            hsSession.setRepeatingBurst(requestList, captureCallback, handler)
                            currentModeLabel = "id${attempt.candidate.cameraId} HS-GL1"
                            lastIsHighSpeed = true
                            emitModeInfo(isHighSpeed = true)
                        } catch (e: Exception) {
                            logAttemptFailure(attempt, shortErr(e))
                            advanceAfterFailure(gen, previewTexture, needFreshReopen = isDeadDeviceError(e))
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        if (gen != sessionGeneration || isClosing) return
                        logAttemptFailure(attempt, "cfgFail")
                        advanceAfterFailure(gen, previewTexture, needFreshReopen = false)
                    }
                },
                handler
            )
        } catch (e: Exception) {
            logAttemptFailure(attempt, shortErr(e))
            advanceAfterFailure(gen, previewTexture, needFreshReopen = isDeadDeviceError(e))
        }
    }

    private fun startStandardSession(
        gen: Int,
        camera: CameraDevice,
        surfaceTexture: SurfaceTexture,
        attempt: Attempt
    ) {
        val handler = backgroundHandler ?: return
        releaseSessionSurfaces()

        try {
            surfaceTexture.setDefaultBufferSize(attempt.size.width, attempt.size.height)
            val preview = Surface(surfaceTexture)
            previewSurface = preview

            val reader = ImageReader.newInstance(
                attempt.size.width,
                attempt.size.height,
                ImageFormat.YUV_420_888,
                4
            )
            reader.setOnImageAvailableListener({ ir ->
                val image = try { ir.acquireLatestImage() } catch (_: Exception) { null }
                    ?: return@setOnImageAvailableListener
                try {
                    trackFps(image.timestamp)
                    onFrameAvailable(image)
                } finally {
                    image.close()
                }
            }, handler)
            imageReader = reader

            @Suppress("DEPRECATION")
            camera.createCaptureSession(
                listOf(preview, reader.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (gen != sessionGeneration || isClosing || cameraDevice !== camera || isDeviceDead) {
                            try { session.close() } catch (_: Exception) {}
                            return
                        }
                        captureSession = session
                        try {
                            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                addTarget(preview)
                                addTarget(reader.surface)
                                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, attempt.range)
                                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            }
                            session.setRepeatingRequest(builder.build(), captureCallback, handler)
                            currentModeLabel = "id${attempt.candidate.cameraId} STD"
                            lastIsHighSpeed = false
                            emitModeInfo(isHighSpeed = false)
                        } catch (e: Exception) {
                            if (isDeadDeviceError(e)) {
                                advanceAfterFailure(gen, surfaceTexture, needFreshReopen = true)
                            } else {
                                onError("카메라 캡처 시작 실패: ${e.message}")
                            }
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        if (gen != sessionGeneration || isClosing) return
                        onError("일반 카메라 세션 구성에 실패했습니다.")
                    }
                },
                handler
            )
        } catch (e: Exception) {
            if (isDeadDeviceError(e)) {
                logAttemptFailure(attempt, shortErr(e))
                isDeviceDead = true
                closeCurrentCameraOnly()
                handler.postDelayed({
                    if (gen == sessionGeneration && !isClosing) {
                        openCameraFreshForAttempt(gen, surfaceTexture, attempt)
                    }
                }, 250L)
            } else {
                onError("폴백 카메라 구성 실패: ${e.message}")
            }
        }
    }

    private fun processGlFrame(st: SurfaceTexture) {
        if (eglDisplay === EGL14.EGL_NO_DISPLAY || eglContext === EGL14.EGL_NO_CONTEXT || isClosing) return
        val startNs = SystemClock.elapsedRealtimeNanos()
        try {
            st.updateTexImage()
            val timestampNs = st.timestamp

            GLES20.glViewport(0, 0, glWidth, glHeight)
            GLES20.glUseProgram(glGrayProgram)
            GLES20.glEnableVertexAttribArray(grayPosLoc)
            GLES20.glVertexAttribPointer(grayPosLoc, 2, GLES20.GL_FLOAT, false, 0, quadVertices)
            GLES20.glEnableVertexAttribArray(grayTexLoc)
            GLES20.glVertexAttribPointer(grayTexLoc, 2, GLES20.GL_FLOAT, false, 0, texCoords)

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            glReadBuffer.position(0)
            GLES20.glReadPixels(0, 0, glWidth, glHeight, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, glReadBuffer)

            var p = 0
            for (i in glLumaBytes.indices) {
                glLumaBytes[i] = glReadBuffer.get(p)
                p += 4
            }

            val glDurNs = SystemClock.elapsedRealtimeNanos() - startNs
            glTimeSumNs += glDurNs
            glTimeCount++

            trackFps(timestampNs)
            onLumaFrameAvailable?.invoke(glLumaBytes, glWidth, glHeight, timestampNs)

            val nowMs = SystemClock.elapsedRealtime()
            if (nowMs - lastPreviewSwapMs >= 66L && eglPreviewSurface !== EGL14.EGL_NO_SURFACE) {
                lastPreviewSwapMs = nowMs
                st.getTransformMatrix(stMatrix)

                if (EGL14.eglMakeCurrent(eglDisplay, eglPreviewSurface, eglPreviewSurface, eglContext)) {
                    EGL14.eglQuerySurface(eglDisplay, eglPreviewSurface, EGL14.EGL_WIDTH, queryDim, 0)
                    val pw = queryDim[0].coerceAtLeast(1)
                    EGL14.eglQuerySurface(eglDisplay, eglPreviewSurface, EGL14.EGL_HEIGHT, queryDim, 0)
                    val ph = queryDim[0].coerceAtLeast(1)

                    GLES20.glViewport(0, 0, pw, ph)
                    GLES20.glUseProgram(glColorProgram)
                    GLES20.glUniformMatrix4fv(colorMatLoc, 1, false, stMatrix, 0)
                    GLES20.glEnableVertexAttribArray(colorPosLoc)
                    GLES20.glVertexAttribPointer(colorPosLoc, 2, GLES20.GL_FLOAT, false, 0, quadVertices)
                    GLES20.glEnableVertexAttribArray(colorTexLoc)
                    GLES20.glVertexAttribPointer(colorTexLoc, 2, GLES20.GL_FLOAT, false, 0, texCoords)

                    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

                    EGL14.eglSwapBuffers(eglDisplay, eglPreviewSurface)
                    EGL14.eglMakeCurrent(eglDisplay, eglPbufferSurface, eglPbufferSurface, eglContext)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun isDeadDeviceError(e: Exception): Boolean {
        if (e is CameraAccessException && e.reason == CameraAccessException.CAMERA_DISCONNECTED) {
            return true
        }
        val msg = e.message?.lowercase() ?: ""
        return msg.contains("closed") || msg.contains("disconnected")
    }

    private fun logAttemptFailure(attempt: Attempt, reason: String) {
        val tag = "id${attempt.candidate.cameraId} ${attempt.mode} ${attempt.size.width}x${attempt.size.height}@${attempt.range.upper}"
        diagnosticLog.add("$tag:$reason")
    }

    private fun shortErr(e: Exception): String {
        if (e is CameraAccessException && e.reason == CameraAccessException.CAMERA_DISCONNECTED) {
            return "DISCONNECTED"
        }
        val name = e.javaClass.simpleName
        val msg = e.message?.replace('\n', ' ')?.trim()?.take(48)
        return if (msg.isNullOrEmpty()) name else "$name:$msg"
    }

    private fun formatExposureText(expNs: Long): String {
        if (expNs <= 0L) return ""
        val denom = (1_000_000_000.0 / expNs.toDouble()).roundToInt().coerceAtLeast(1)
        return " · 1/${denom}s"
    }

    private fun emitModeInfo(isHighSpeed: Boolean) {
        val parts = mutableListOf<String>()
        if (lastReportedSensorFps > 0) parts.add("센서 ${lastReportedSensorFps}fps")
        if (lastReportedHwFps > 0) {
            parts.add("HW ${lastReportedHwFps}fps${formatExposureText(lastExposureNs)}")
        }
        if (lastBurstSize > 0) parts.add("b=$lastBurstSize")
        if (lastReportedGlMs > 0.0) {
            parts.add(String.format(Locale.US, "gl %.1fms", lastReportedGlMs))
        }
        val diagTail = if (parts.isNotEmpty()) " | " + parts.joinToString(" | ") else ""
        val failTail = if (diagnosticLog.isNotEmpty()) {
            "\n실패: " + diagnosticLog.take(3).joinToString(" | ")
        } else {
            ""
        }

        val stdWithDiag = "$supportedStandardSummary [$currentModeLabel]$diagTail$failTail"
        val info = CameraModeInfo(
            cameraId = activeCameraId ?: "0",
            width = activeSize.width,
            height = activeSize.height,
            targetFpsMin = activeRange.lower,
            targetFpsMax = activeRange.upper,
            isHighSpeedSession = isHighSpeed,
            supportedHighSpeedSummary = supportedHighSpeedSummary,
            supportedStandardSummary = stdWithDiag
        )
        onModeInfoReady(info)
    }

    private fun trackFps(sensorTimestampNs: Long) {
        if (lastSensorTimestampNs != 0L && sensorTimestampNs > lastSensorTimestampNs) {
            val dtNs = sensorTimestampNs - lastSensorTimestampNs
            if (dtNs in 1_000_000L..500_000_000L) {
                sensorDtSumNs += dtNs
                sensorDtCount++
            }
        }
        lastSensorTimestampNs = sensorTimestampNs

        val now = SystemClock.elapsedRealtime()
        if (fpsWindowStartMs == 0L) {
            fpsWindowStartMs = now
            frameCounter = 1
            return
        }
        frameCounter++
        val elapsed = now - fpsWindowStartMs
        if (elapsed >= 1000L) {
            val callbackFps = ((frameCounter * 1000.0) / elapsed).toInt()
            val avgSensorFps = if (sensorDtCount > 0 && sensorDtSumNs > 0L) {
                (1_000_000_000.0 / (sensorDtSumNs.toDouble() / sensorDtCount.toDouble())).toInt()
            } else 0
            val avgHwFps = if (hwDtCount > 0 && hwDtSumNs > 0L) {
                (1_000_000_000.0 / (hwDtSumNs.toDouble() / hwDtCount.toDouble())).toInt()
            } else 0
            val avgGlMs = if (glTimeCount > 0) {
                (glTimeSumNs.toDouble() / glTimeCount.toDouble()) / 1_000_000.0
            } else 0.0

            onFpsUpdated(callbackFps)
            if (avgSensorFps > 0) lastReportedSensorFps = avgSensorFps
            if (avgHwFps > 0) lastReportedHwFps = avgHwFps
            if (avgGlMs > 0.0) lastReportedGlMs = avgGlMs

            if (now - lastDiagEmitMs >= 1000L) {
                lastDiagEmitMs = now
                emitModeInfo(isHighSpeed = lastIsHighSpeed)
            }

            frameCounter = 0
            fpsWindowStartMs = now
            sensorDtSumNs = 0L
            sensorDtCount = 0
            hwDtSumNs = 0L
            hwDtCount = 0
            glTimeSumNs = 0L
            glTimeCount = 0
        }
    }

    private fun safeGetHighSpeedRanges(map: StreamConfigurationMap): List<Range<Int>> {
        return try {
            map.highSpeedVideoFpsRanges?.toList() ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun safeGetHsSizes(map: StreamConfigurationMap, range: Range<Int>): List<Size> {
        return try {
            map.getHighSpeedVideoSizesFor(range)?.toList() ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun chooseBestStandardMode(
        map: StreamConfigurationMap,
        stdRanges: List<Range<Int>>
    ): Pair<Size, Range<Int>> {
        val preferredRange = stdRanges
            .sortedWith(
                compareByDescending<Range<Int>> { it.upper }
                    .thenByDescending { it.lower == it.upper }
                    .thenByDescending { it.lower }
            )
            .firstOrNull { it.upper >= 60 }
            ?: stdRanges.firstOrNull { it.upper >= 30 && it.lower >= 30 }
            ?: stdRanges.maxByOrNull { it.upper }
            ?: Range(30, 30)

        val sizes = map.getOutputSizes(ImageFormat.YUV_420_888)?.toList()
            ?: listOf(Size(1280, 720))
        val targetPixels = 1280 * 720
        val pool = sizes.filter { it.width * it.height <= 1920 * 1080 }.ifEmpty { sizes }
        val chosenSize = pool.minByOrNull { abs(it.width * it.height - targetPixels) } ?: pool.first()
        return chosenSize to preferredRange
    }

    // ---- EGL14 / GLES20 helpers ----

    private fun initEglAndShaders(preview: Surface): Boolean {
        return try {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (eglDisplay === EGL14.EGL_NO_DISPLAY) return false
            val version = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) return false

            val configAttribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT or EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) ||
                numConfigs[0] <= 0
            ) return false
            val config = configs[0] ?: return false

            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (eglContext === EGL14.EGL_NO_CONTEXT || EGL14.eglGetError() != EGL14.EGL_SUCCESS) {
                releaseGlResources()
                return false
            }

            val pbufferAttribs = intArrayOf(
                EGL14.EGL_WIDTH, glWidth,
                EGL14.EGL_HEIGHT, glHeight,
                EGL14.EGL_NONE
            )
            eglPbufferSurface = EGL14.eglCreatePbufferSurface(eglDisplay, config, pbufferAttribs, 0)
            if (eglPbufferSurface === EGL14.EGL_NO_SURFACE || EGL14.eglGetError() != EGL14.EGL_SUCCESS) {
                releaseGlResources()
                return false
            }

            val winAttribs = intArrayOf(EGL14.EGL_NONE)
            eglPreviewSurface = EGL14.eglCreateWindowSurface(eglDisplay, config, preview, winAttribs, 0)
            if (eglPreviewSurface === EGL14.EGL_NO_SURFACE || EGL14.eglGetError() != EGL14.EGL_SUCCESS) {
                releaseGlResources()
                return false
            }

            if (EGL14.eglMakeCurrent(eglDisplay, eglPreviewSurface, eglPreviewSurface, eglContext)) {
                EGL14.eglSwapInterval(eglDisplay, 0)
            }

            if (!EGL14.eglMakeCurrent(eglDisplay, eglPbufferSurface, eglPbufferSurface, eglContext) ||
                EGL14.eglGetError() != EGL14.EGL_SUCCESS
            ) {
                releaseGlResources()
                return false
            }

            val texIds = IntArray(1)
            GLES20.glGenTextures(1, texIds, 0)
            oesTextureId = texIds[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            glGrayProgram = linkProgram(VERTEX_SHADER_SIMPLE, FRAGMENT_SHADER_GRAY)
            glColorProgram = linkProgram(VERTEX_SHADER_MATRIX, FRAGMENT_SHADER_COLOR)
            if (glGrayProgram == 0 || glColorProgram == 0) {
                releaseGlResources()
                return false
            }

            grayPosLoc = GLES20.glGetAttribLocation(glGrayProgram, "aPosition")
            grayTexLoc = GLES20.glGetAttribLocation(glGrayProgram, "aTexCoord")
            colorPosLoc = GLES20.glGetAttribLocation(glColorProgram, "aPosition")
            colorTexLoc = GLES20.glGetAttribLocation(glColorProgram, "aTexCoord")
            colorMatLoc = GLES20.glGetUniformLocation(glColorProgram, "uTexMatrix")
            true
        } catch (_: Exception) {
            releaseGlResources()
            false
        }
    }

    private fun linkProgram(vsSrc: String, fsSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vsSrc)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fsSrc)
        return GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, vs)
            GLES20.glAttachShader(it, fs)
            GLES20.glLinkProgram(it)
        }
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        return shader
    }

    private fun releaseGlResources() {
        try { glInputSurface?.release() } catch (_: Exception) {}
        glInputSurface = null
        try { glInputTexture?.release() } catch (_: Exception) {}
        glInputTexture = null

        if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
            try {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglPreviewSurface !== EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglPreviewSurface)
                if (eglPbufferSurface !== EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglPbufferSurface)
                if (eglContext !== EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglTerminate(eglDisplay)
            } catch (_: Exception) {}
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglPbufferSurface = EGL14.EGL_NO_SURFACE
        eglPreviewSurface = EGL14.EGL_NO_SURFACE
        glGrayProgram = 0
        glColorProgram = 0
        oesTextureId = 0
        grayPosLoc = -1
        grayTexLoc = -1
        colorPosLoc = -1
        colorTexLoc = -1
        colorMatLoc = -1
    }

    companion object {
        private val quadVertices: FloatBuffer = ByteBuffer
            .allocateDirect(8 * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
                position(0)
            }

        private val texCoords: FloatBuffer = ByteBuffer
            .allocateDirect(8 * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
                position(0)
            }

        private const val VERTEX_SHADER_SIMPLE = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = aTexCoord;
            }
        """

        private const val VERTEX_SHADER_MATRIX = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
        """

        private const val FRAGMENT_SHADER_GRAY = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES sTexture;
            varying vec2 vTexCoord;
            void main() {
                vec4 c = texture2D(sTexture, vTexCoord);
                float y = dot(c.rgb, vec3(0.299, 0.587, 0.114));
                gl_FragColor = vec4(y, y, y, 1.0);
            }
        """

        private const val FRAGMENT_SHADER_COLOR = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES sTexture;
            varying vec2 vTexCoord;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """
    }
}
