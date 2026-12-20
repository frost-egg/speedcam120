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
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Range
import android.util.Size
import android.view.Surface
import com.speedcam120.app.model.CameraModeInfo
import kotlin.math.abs

/**
 * Camera2 High-Speed controller targeting 240fps -> 120fps -> 60fps -> 30fps.
 * Uses CameraConstrainedHighSpeedCaptureSession when supported with ImageReader,
 * and gracefully falls back to a standard CameraCaptureSession if a device rejects
 * constrained high-speed YUV_420_888 output.
 */
class HighSpeedCameraController(
    private val context: Context,
    private val onFrameAvailable: (Image) -> Unit,
    private val onFpsUpdated: (measuredFps: Int) -> Unit,
    private val onModeInfoReady: (CameraModeInfo) -> Unit,
    private val onSensorOrientation: (degrees: Int) -> Unit,
    private val onError: (message: String) -> Unit
) {

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var previewSurface: Surface? = null

    private var activeCameraId: String? = null
    private var activeSize: Size = Size(1280, 720)
    private var activeRange: Range<Int> = Range(30, 30)
    private var supportedHighSpeedSummary: String = "없음"
    private var supportedStandardSummary: String = "30fps"
    private var triedFallbackToStandard = false
    private var currentSurfaceTexture: SurfaceTexture? = null

    // FPS counter state (updated on camera background thread)
    private var frameCounter = 0
    private var fpsWindowStartMs = 0L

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
        currentSurfaceTexture = surfaceTexture
        triedFallbackToStandard = false

        try {
            val cameraId = selectRearCameraId() ?: run {
                onError("후면 카메라를 찾을 수 없습니다.")
                return
            }
            activeCameraId = cameraId

            val characteristics = cameraManager.getCameraCharacteristics(cameraId)
            val sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            onSensorOrientation(sensorOrientation)

            val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            if (map == null) {
                onError("카메라 스트림 구성 정보를 읽을 수 없습니다.")
                return
            }

            // Diagnostics summaries
            val hsRanges = safeGetHighSpeedRanges(map)
            supportedHighSpeedSummary = if (hsRanges.isEmpty()) {
                "미지원"
            } else {
                hsRanges.map { it.upper }.distinct().sortedDescending().joinToString("/") { "${it}" } + "fps"
            }

            val stdRanges = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ?.toList() ?: emptyList()
            supportedStandardSummary = stdRanges
                .map { it.upper }
                .distinct()
                .sortedDescending()
                .joinToString("/") { "$it" } + "fps"

            // Pick best mode: try High-Speed (240 -> 120), else Standard (60 -> 30).
            val hsChoice = chooseBestHighSpeedMode(map, hsRanges)
            val useHighSpeed = hsChoice != null

            if (hsChoice != null) {
                activeSize = hsChoice.first
                activeRange = hsChoice.second
            } else {
                val stdChoice = chooseBestStandardMode(map, stdRanges)
                activeSize = stdChoice.first
                activeRange = stdChoice.second
            }

            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    if (useHighSpeed) {
                        createSession(camera, surfaceTexture, useHighSpeedSession = true)
                    } else {
                        createSession(camera, surfaceTexture, useHighSpeedSession = false)
                    }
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

        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null

        try {
            previewSurface?.release()
        } catch (_: Exception) {
        }
        previewSurface = null
    }

    private fun createSession(
        camera: CameraDevice,
        surfaceTexture: SurfaceTexture,
        useHighSpeedSession: Boolean
    ) {
        val handler = backgroundHandler ?: return

        try {
            imageReader?.close()
            previewSurface?.release()
        } catch (_: Exception) {
        }

        val targetSize = activeSize
        val targetRange = activeRange

        surfaceTexture.setDefaultBufferSize(targetSize.width, targetSize.height)
        val preview = Surface(surfaceTexture)
        previewSurface = preview

        val reader = ImageReader.newInstance(
            targetSize.width,
            targetSize.height,
            ImageFormat.YUV_420_888,
            4
        )
        reader.setOnImageAvailableListener({ ir ->
            val image = try {
                ir.acquireLatestImage()
            } catch (_: Exception) {
                null
            } ?: return@setOnImageAvailableListener

            try {
                trackFps()
                onFrameAvailable(image)
            } finally {
                image.close()
            }
        }, handler)
        imageReader = reader

        val surfaces = listOf(preview, reader.surface)

        if (useHighSpeedSession) {
            try {
                @Suppress("DEPRECATION")
                camera.createConstrainedHighSpeedCaptureSession(
                    surfaces,
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(session: CameraCaptureSession) {
                            if (cameraDevice == null) return
                            captureSession = session
                            val hsSession = session as? CameraConstrainedHighSpeedCaptureSession
                            if (hsSession == null) {
                                fallbackToStandard(camera, surfaceTexture)
                                return
                            }
                            try {
                                val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                    addTarget(preview)
                                    addTarget(reader.surface)
                                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, targetRange)
                                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                                    set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO)
                                }
                                val requestList = hsSession.createHighSpeedRequestList(builder.build())
                                hsSession.setRepeatingBurst(requestList, null, handler)
                                emitModeInfo(isHighSpeed = true)
                            } catch (e: Exception) {
                                fallbackToStandard(camera, surfaceTexture)
                            }
                        }

                        override fun onConfigureFailed(session: CameraCaptureSession) {
                            fallbackToStandard(camera, surfaceTexture)
                        }
                    },
                    handler
                )
            } catch (e: Exception) {
                fallbackToStandard(camera, surfaceTexture)
            }
        } else {
            try {
                @Suppress("DEPRECATION")
                camera.createCaptureSession(
                    surfaces,
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(session: CameraCaptureSession) {
                            if (cameraDevice == null) return
                            captureSession = session
                            try {
                                val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                    addTarget(preview)
                                    addTarget(reader.surface)
                                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, targetRange)
                                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                                }
                                session.setRepeatingRequest(builder.build(), null, handler)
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
                onError("일반 카메라 세션 생성 실패: ${e.message}")
            }
        }
    }

    private fun fallbackToStandard(camera: CameraDevice, surfaceTexture: SurfaceTexture) {
        if (triedFallbackToStandard) {
            onError("고속 및 일반 카메라 세션 모두 구성에 실패했습니다.")
            return
        }
        triedFallbackToStandard = true

        val cameraId = activeCameraId ?: return
        try {
            val chars = cameraManager.getCameraCharacteristics(cameraId)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
            val stdRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ?.toList() ?: emptyList()
            val choice = chooseBestStandardMode(map, stdRanges)
            activeSize = choice.first
            activeRange = choice.second
            createSession(camera, surfaceTexture, useHighSpeedSession = false)
        } catch (e: Exception) {
            onError("폴백 카메라 구성 실패: ${e.message}")
        }
    }

    private fun emitModeInfo(isHighSpeed: Boolean) {
        val info = CameraModeInfo(
            cameraId = activeCameraId ?: "0",
            width = activeSize.width,
            height = activeSize.height,
            targetFpsMin = activeRange.lower,
            targetFpsMax = activeRange.upper,
            isHighSpeedSession = isHighSpeed,
            supportedHighSpeedSummary = supportedHighSpeedSummary,
            supportedStandardSummary = supportedStandardSummary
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
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            if (facing == CameraCharacteristics.LENS_FACING_BACK) {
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

    /**
     * Picks the best high-speed mode prioritizing: 240fps -> 120fps, fixed range over variable,
     * and balanced resolution closest to 1280x720 (so frame processing never stalls).
     */
    private fun chooseBestHighSpeedMode(
        map: StreamConfigurationMap,
        hsRanges: List<Range<Int>>
    ): Pair<Size, Range<Int>>? {
        val candidates = hsRanges
            .filter { it.upper >= 120 }
            .sortedWith(
                compareByDescending<Range<Int>> {
                    when {
                        it.upper >= 240 -> 240
                        it.upper >= 120 -> 120
                        else -> it.upper
                    }
                }
                    .thenByDescending { it.lower == it.upper } // prefer fixed [120,120] / [240,240]
                    .thenByDescending { it.lower }
            )

        for (range in candidates) {
            val sizes = try {
                map.getHighSpeedVideoSizesFor(range)?.toList() ?: emptyList()
            } catch (_: Exception) {
                emptyList()
            }
            if (sizes.isNotEmpty()) {
                val chosenSize = pickBalancedSize(sizes, preferWidth = 1280, preferHeight = 720)
                return chosenSize to range
            }
        }
        return null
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
        val chosenSize = pickBalancedSize(sizes, preferWidth = 1280, preferHeight = 720)
        return chosenSize to preferredRange
    }

    private fun pickBalancedSize(
        sizes: List<Size>,
        preferWidth: Int,
        preferHeight: Int
    ): Size {
        val targetPixels = preferWidth * preferHeight
        // Prefer <= 1280x720 for ultra-low CPU cost, closest to 720p.
        val reasonable = sizes.filter { it.width * it.height <= 1920 * 1080 }
        val pool = if (reasonable.isNotEmpty()) reasonable else sizes
        return pool.minByOrNull { abs(it.width * it.height - targetPixels) } ?: pool.first()
    }
}
