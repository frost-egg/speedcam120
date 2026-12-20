package com.speedcam120.app.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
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
import kotlin.math.abs

/**
 * Camera2 High-Speed controller targeting 120fps / 240fps on Samsung Galaxy & Pixel devices.
 *
 * Strategy order:
 *  1) GL1: CameraConstrainedHighSpeedCaptureSession with ONLY ONE SurfaceTexture (glInputSurface).
 *     - Fixes Samsung Galaxy IllegalArgumentException when passing two SurfaceTexture surfaces!
 *     - Renders every frame at 120/240fps to a 160x90 grayscale Pbuffer -> glReadPixels luma.
 *     - Renders color preview to TextureView's EGLWindowSurface throttled to ~30fps.
 *  2) YUV: CameraConstrainedHighSpeedCaptureSession with Preview + ImageReader(YUV_420_888).
 *  3) STD: Standard CameraCaptureSession fallback (60fps -> 30fps) with full error diagnostic text.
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

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var previewSurface: Surface? = null

    // EGL14 / GLES20 resources for single-surface HS mode (GL1)
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglPbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var eglPreviewSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var glGrayProgram: Int = 0
    private var glColorProgram: Int = 0
    private var oesTextureId: Int = 0
    private var glInputTexture: SurfaceTexture? = null
    private var glInputSurface: Surface? = null
    private val stMatrix = FloatArray(16)
    private val queryDim = IntArray(1)

    private val glWidth = 160
    private val glHeight = 90
    private val glReadBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(glWidth * glHeight * 4).order(ByteOrder.nativeOrder())
    private val glLumaBytes = ByteArray(glWidth * glHeight)
    private var glFrameCounter = 0

    private var activeCameraId: String? = null
    private var activeSize: Size = Size(1280, 720)
    private var activeRange: Range<Int> = Range(30, 30)
    private var supportedHighSpeedSummary: String = "없음"
    private var supportedStandardSummary: String = "30fps"
    private val diagnosticLog = mutableListOf<String>()

    private var hsAttempts: List<HsAttempt> = emptyList()
    private var hsAttemptIndex = 0
    private var currentModeLabel: String = ""

    private var frameCounter = 0
    private var fpsWindowStartMs = 0L

    private data class HsAttempt(
        val size: Size,
        val range: Range<Int>,
        val useSingleGlSurface: Boolean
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

    @SuppressLint("MissingPermission")
    fun openCamera(surfaceTexture: SurfaceTexture) {
        startBackgroundThread()
        diagnosticLog.clear()
        hsAttemptIndex = 0

        try {
            val cameraId = selectRearCameraId() ?: run {
                onError("후면 카메라를 찾을 수 없습니다.")
                return
            }
            activeCameraId = cameraId

            val characteristics = cameraManager.getCameraCharacteristics(cameraId)
            val sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            onSensorOrientation(sensorOrientation)

            val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: run {
                onError("카메라 스트림 구성 정보를 읽을 수 없습니다.")
                return
            }

            val hsRanges = safeGetHighSpeedRanges(map)
            supportedHighSpeedSummary = if (hsRanges.isEmpty()) {
                "미지원"
            } else {
                hsRanges.map { it.upper }.distinct().sortedDescending().joinToString("/") { "$it" } + "fps"
            }

            val stdRanges = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ?.toList() ?: emptyList()
            supportedStandardSummary = stdRanges
                .map { it.upper }
                .distinct()
                .sortedDescending()
                .joinToString("/") { "$it" } + "fps"

            hsAttempts = buildHighSpeedAttemptPlan(map, hsRanges)

            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    runNextAttempt(camera, surfaceTexture)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                    onError("카메라 오류 (코드: $error)")
                }
            }, backgroundHandler)
        } catch (e: CameraAccessException) {
            onError("카메라 접근 실패: ${e.message}")
        } catch (e: Exception) {
            onError("카메라 초기화 실패: ${e.message}")
        }
    }

    fun closeCamera() {
        try {
            captureSession?.stopRepeating()
        } catch (_: Exception) {
        }
        try {
            captureSession?.close()
        } catch (_: Exception) {
        }
        captureSession = null

        try {
            cameraDevice?.close()
        } catch (_: Exception) {
        }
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

    private fun buildHighSpeedAttemptPlan(
        map: StreamConfigurationMap,
        hsRanges: List<Range<Int>>
    ): List<HsAttempt> {
        val candidates = hsRanges
            .filter { it.upper >= 120 }
            .distinctBy { "${it.lower}-${it.upper}" }
            .sortedWith(
                compareByDescending<Range<Int>> {
                    when {
                        it.upper == 120 -> 300
                        it.upper >= 240 -> 240
                        else -> it.upper
                    }
                }
                    .thenByDescending { it.lower == it.upper }
                    .thenByDescending { it.lower }
            )

        val uniquePairs = linkedMapOf<String, Pair<Size, Range<Int>>>()
        for (range in candidates) {
            val sizes = try {
                map.getHighSpeedVideoSizesFor(range)?.toList() ?: emptyList()
            } catch (_: Exception) {
                emptyList()
            }
            val sortedSizes = sizes.sortedBy {
                val px = it.width * it.height
                when {
                    it.width == 1280 && it.height == 720 -> 0
                    px <= 1280 * 720 -> 1000 + abs(px - 1280 * 720)
                    else -> 2_000_000 + px
                }
            }
            for (s in sortedSizes.take(2)) {
                val key = "${s.width}x${s.height}@${range.lower}-${range.upper}"
                uniquePairs.putIfAbsent(key, s to range)
            }
        }

        val pairs = uniquePairs.values.toList()
        val attempts = mutableListOf<HsAttempt>()
        if (onLumaFrameAvailable != null) {
            for ((s, r) in pairs.take(4)) {
                attempts.add(HsAttempt(s, r, useSingleGlSurface = true))
            }
        }
        for ((s, r) in pairs.take(3)) {
            attempts.add(HsAttempt(s, r, useSingleGlSurface = false))
        }
        return attempts
    }

    private fun runNextAttempt(camera: CameraDevice, surfaceTexture: SurfaceTexture) {
        if (hsAttemptIndex < hsAttempts.size) {
            val attempt = hsAttempts[hsAttemptIndex++]
            activeSize = attempt.size
            activeRange = attempt.range
            if (attempt.useSingleGlSurface) {
                trySingleGlHighSpeedSession(camera, surfaceTexture, attempt)
            } else {
                tryYuvHighSpeedSession(camera, surfaceTexture, attempt)
            }
        } else {
            fallbackToStandard(camera, surfaceTexture)
        }
    }

    /**
     * Single-surface GL High-Speed mode:
     * Feeds ONLY ONE SurfaceTexture (glInputSurface) into CameraConstrainedHighSpeedCaptureSession.
     * Avoids Samsung Galaxy IllegalArgumentException caused by passing 2 SurfaceTexture surfaces!
     */
    private fun trySingleGlHighSpeedSession(
        camera: CameraDevice,
        previewTexture: SurfaceTexture,
        attempt: HsAttempt
    ) {
        val handler = backgroundHandler ?: return
        releaseSessionSurfaces()

        val tag = "GL1 ${attempt.size.width}x${attempt.size.height}@${attempt.range.lower}-${attempt.range.upper}"
        try {
            val preview = Surface(previewTexture)
            previewSurface = preview

            if (!initEglAndShaders(preview)) {
                diagnosticLog.add("$tag:eglInitFail")
                runNextAttempt(camera, previewTexture)
                return
            }

            val inputTex = SurfaceTexture(oesTextureId).apply {
                setDefaultBufferSize(attempt.size.width, attempt.size.height)
                setOnFrameAvailableListener({ st -> processGlFrame(st) }, handler)
            }
            glInputTexture = inputTex
            val analysisSurface = Surface(inputTex)
            glInputSurface = analysisSurface
            glFrameCounter = 0

            @Suppress("DEPRECATION")
            camera.createConstrainedHighSpeedCaptureSession(
                listOf(analysisSurface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (cameraDevice == null) return
                        captureSession = session
                        val hsSession = session as? CameraConstrainedHighSpeedCaptureSession
                        if (hsSession == null) {
                            diagnosticLog.add("$tag:notHS")
                            runNextAttempt(camera, previewTexture)
                            return
                        }
                        try {
                            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                addTarget(analysisSurface)
                                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, attempt.range)
                                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            }
                            hsSession.setRepeatingBurst(
                                hsSession.createHighSpeedRequestList(builder.build()),
                                null,
                                handler
                            )
                            currentModeLabel = "HS-GL1"
                            emitModeInfo(isHighSpeed = true)
                        } catch (e: Exception) {
                            diagnosticLog.add("$tag:req(${shortErr(e)})")
                            runNextAttempt(camera, previewTexture)
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        diagnosticLog.add("$tag:cfgFail")
                        runNextAttempt(camera, previewTexture)
                    }
                },
                handler
            )
        } catch (e: Exception) {
            diagnosticLog.add("$tag:${shortErr(e)}")
            runNextAttempt(camera, previewTexture)
        }
    }

    private fun processGlFrame(st: SurfaceTexture) {
        if (eglDisplay === EGL14.EGL_NO_DISPLAY || eglContext === EGL14.EGL_NO_CONTEXT) return
        try {
            // 1) Analysis pass: offscreen 160x90 grayscale Pbuffer at full 120/240fps
            EGL14.eglMakeCurrent(eglDisplay, eglPbufferSurface, eglPbufferSurface, eglContext)
            st.updateTexImage()
            val timestampNs = st.timestamp

            GLES20.glViewport(0, 0, glWidth, glHeight)
            GLES20.glUseProgram(glGrayProgram)
            val posLoc = GLES20.glGetAttribLocation(glGrayProgram, "aPosition")
            val texLoc = GLES20.glGetAttribLocation(glGrayProgram, "aTexCoord")
            GLES20.glEnableVertexAttribArray(posLoc)
            GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 0, quadVertices)
            GLES20.glEnableVertexAttribArray(texLoc)
            GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 0, texCoords)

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

            trackFps()
            onLumaFrameAvailable?.invoke(glLumaBytes, glWidth, glHeight, timestampNs)

            // 2) Preview pass: render color preview to TextureView throttled to ~30fps
            val previewStep = (activeRange.upper / 30).coerceAtLeast(1)
            if (glFrameCounter++ % previewStep == 0 && eglPreviewSurface !== EGL14.EGL_NO_SURFACE) {
                st.getTransformMatrix(stMatrix)
                EGL14.eglMakeCurrent(eglDisplay, eglPreviewSurface, eglPreviewSurface, eglContext)
                EGL14.eglQuerySurface(eglDisplay, eglPreviewSurface, EGL14.EGL_WIDTH, queryDim, 0)
                val pw = queryDim[0].coerceAtLeast(1)
                EGL14.eglQuerySurface(eglDisplay, eglPreviewSurface, EGL14.EGL_HEIGHT, queryDim, 0)
                val ph = queryDim[0].coerceAtLeast(1)

                GLES20.glViewport(0, 0, pw, ph)
                GLES20.glUseProgram(glColorProgram)
                val cPosLoc = GLES20.glGetAttribLocation(glColorProgram, "aPosition")
                val cTexLoc = GLES20.glGetAttribLocation(glColorProgram, "aTexCoord")
                val matLoc = GLES20.glGetUniformLocation(glColorProgram, "uTexMatrix")
                GLES20.glUniformMatrix4fv(matLoc, 1, false, stMatrix, 0)
                GLES20.glEnableVertexAttribArray(cPosLoc)
                GLES20.glVertexAttribPointer(cPosLoc, 2, GLES20.GL_FLOAT, false, 0, quadVertices)
                GLES20.glEnableVertexAttribArray(cTexLoc)
                GLES20.glVertexAttribPointer(cTexLoc, 2, GLES20.GL_FLOAT, false, 0, texCoords)

                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

                EGL14.eglSwapBuffers(eglDisplay, eglPreviewSurface)
            }
        } catch (_: Exception) {
        }
    }

    private fun tryYuvHighSpeedSession(
        camera: CameraDevice,
        surfaceTexture: SurfaceTexture,
        attempt: HsAttempt
    ) {
        val handler = backgroundHandler ?: return
        releaseSessionSurfaces()

        val tag = "YUV ${attempt.size.width}x${attempt.size.height}@${attempt.range.lower}-${attempt.range.upper}"
        try {
            surfaceTexture.setDefaultBufferSize(attempt.size.width, attempt.size.height)
            val preview = Surface(surfaceTexture)
            previewSurface = preview

            val reader = ImageReader.newInstance(
                attempt.size.width,
                attempt.size.height,
                ImageFormat.YUV_420_888,
                6
            )
            reader.setOnImageAvailableListener({ ir ->
                val image = try { ir.acquireLatestImage() } catch (_: Exception) { null }
                    ?: return@setOnImageAvailableListener
                try {
                    trackFps()
                    onFrameAvailable(image)
                } finally {
                    image.close()
                }
            }, handler)
            imageReader = reader

            @Suppress("DEPRECATION")
            camera.createConstrainedHighSpeedCaptureSession(
                listOf(preview, reader.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (cameraDevice == null) return
                        captureSession = session
                        val hsSession = session as? CameraConstrainedHighSpeedCaptureSession
                        if (hsSession == null) {
                            diagnosticLog.add("$tag:notHS")
                            runNextAttempt(camera, surfaceTexture)
                            return
                        }
                        try {
                            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                addTarget(preview)
                                addTarget(reader.surface)
                                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, attempt.range)
                                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            }
                            hsSession.setRepeatingBurst(
                                hsSession.createHighSpeedRequestList(builder.build()),
                                null,
                                handler
                            )
                            currentModeLabel = "HS-YUV"
                            emitModeInfo(isHighSpeed = true)
                        } catch (e: Exception) {
                            diagnosticLog.add("$tag:req(${shortErr(e)})")
                            runNextAttempt(camera, surfaceTexture)
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        diagnosticLog.add("$tag:cfgFail")
                        runNextAttempt(camera, surfaceTexture)
                    }
                },
                handler
            )
        } catch (e: Exception) {
            diagnosticLog.add("$tag:${shortErr(e)}")
            runNextAttempt(camera, surfaceTexture)
        }
    }

    private fun fallbackToStandard(camera: CameraDevice, surfaceTexture: SurfaceTexture) {
        releaseSessionSurfaces()
        val cameraId = activeCameraId ?: return
        val handler = backgroundHandler ?: return
        try {
            val chars = cameraManager.getCameraCharacteristics(cameraId)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
            val stdRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ?.toList() ?: emptyList()
            val choice = chooseBestStandardMode(map, stdRanges)
            activeSize = choice.first
            activeRange = choice.second

            surfaceTexture.setDefaultBufferSize(activeSize.width, activeSize.height)
            val preview = Surface(surfaceTexture)
            previewSurface = preview

            val reader = ImageReader.newInstance(
                activeSize.width,
                activeSize.height,
                ImageFormat.YUV_420_888,
                4
            )
            reader.setOnImageAvailableListener({ ir ->
                val image = try { ir.acquireLatestImage() } catch (_: Exception) { null }
                    ?: return@setOnImageAvailableListener
                try {
                    trackFps()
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
                        if (cameraDevice == null) return
                        captureSession = session
                        try {
                            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                addTarget(preview)
                                addTarget(reader.surface)
                                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, activeRange)
                                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            }
                            session.setRepeatingRequest(builder.build(), null, handler)
                            currentModeLabel = "STD"
                            emitModeInfo(isHighSpeed = false)
                        } catch (e: Exception) {
                            onError("카메라 캡처 시작 실패: ${e.message}")
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        onError("카메라 세션 구성에 실패했습니다.")
                    }
                },
                handler
            )
        } catch (e: Exception) {
            onError("폴백 카메라 구성 실패: ${e.message}")
        }
    }

    private fun shortErr(e: Exception): String {
        val name = e.javaClass.simpleName
        val msg = e.message?.replace('\n', ' ')?.trim()?.take(80)
        return if (msg.isNullOrEmpty()) name else "$name: $msg"
    }

    private fun emitModeInfo(isHighSpeed: Boolean) {
        val stdWithDiag = if (!isHighSpeed && diagnosticLog.isNotEmpty()) {
            val shortDiag = diagnosticLog.take(2).joinToString(" | ")
            "$supportedStandardSummary\n실패: $shortDiag"
        } else {
            "$supportedStandardSummary [$currentModeLabel]"
        }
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

    private fun trackFps() {
        val now = SystemClock.elapsedRealtime()
        if (fpsWindowStartMs == 0L) {
            fpsWindowStartMs = now
            frameCounter = 1
            return
        }
        frameCounter++
        val elapsed = now - fpsWindowStartMs
        if (elapsed >= 1000L) {
            val fps = ((frameCounter * 1000.0) / elapsed).toInt()
            onFpsUpdated(fps)
            frameCounter = 0
            fpsWindowStartMs = now
        }
    }

    private fun selectRearCameraId(): String? {
        for (id in cameraManager.cameraIdList) {
            val chars = cameraManager.getCameraCharacteristics(id)
            if (chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                return id
            }
        }
        return cameraManager.cameraIdList.firstOrNull()
    }

    private fun safeGetHighSpeedRanges(map: StreamConfigurationMap): List<Range<Int>> {
        return try {
            map.highSpeedVideoFpsRanges?.toList() ?: emptyList()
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
            if (eglContext === EGL14.EGL_NO_CONTEXT) return false

            val pbufferAttribs = intArrayOf(
                EGL14.EGL_WIDTH, glWidth,
                EGL14.EGL_HEIGHT, glHeight,
                EGL14.EGL_NONE
            )
            eglPbufferSurface = EGL14.eglCreatePbufferSurface(eglDisplay, config, pbufferAttribs, 0)
            if (eglPbufferSurface === EGL14.EGL_NO_SURFACE) return false

            val winAttribs = intArrayOf(EGL14.EGL_NONE)
            eglPreviewSurface = EGL14.eglCreateWindowSurface(eglDisplay, config, preview, winAttribs, 0)

            if (!EGL14.eglMakeCurrent(eglDisplay, eglPbufferSurface, eglPbufferSurface, eglContext)) return false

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
            glGrayProgram != 0 && glColorProgram != 0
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
