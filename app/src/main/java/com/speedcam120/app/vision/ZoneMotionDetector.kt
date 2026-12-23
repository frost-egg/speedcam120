package com.speedcam120.app.vision

import android.media.Image
import com.speedcam120.app.model.ZoneConfig
import com.speedcam120.app.model.ZoneEnergyResult
import com.speedcam120.app.model.ZoneOrientation
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Ultra-fast luminance (Y-plane) zone motion detector designed for 120/240fps Camera2 frames.
 * Supports BOTH:
 *  - Image (YUV_420_888) direct Y-plane reading
 *  - Compact grayscale ByteArray from EGL14/GLES20 SurfaceTexture readback (Samsung HS mode)
 * Includes a global camera-shake guard so handholding doesn't trigger fake speeds.
 */
class ZoneMotionDetector {

    @Volatile
    private var zoneConfig: ZoneConfig = ZoneConfig()

    /** Sensitivity 1..100 (higher = more sensitive, lower diff threshold). */
    @Volatile
    private var sensitivity: Int = 60

    /** Sensor-to-portrait clockwise rotation in degrees (typically 90 for rear cameras). */
    @Volatile
    private var sensorRotationDegrees: Int = 90

    @Volatile
    private var needsReset: Boolean = true

    private var prevZone1: IntArray = IntArray(0)
    private var prevZone2: IntArray = IntArray(0)
    private var lastWidth = 0
    private var lastHeight = 0
    private var warmupFrames = 0

    // Pre-allocated Top-K buffers to avoid GC pressure at 240fps.
    private val topK = 16
    private val topBuffer1 = IntArray(topK)
    private val topBuffer2 = IntArray(topK)

    fun updateZoneConfig(config: ZoneConfig) {
        zoneConfig = config
        needsReset = true
    }

    fun updateSensitivity(value: Int) {
        sensitivity = value.coerceIn(1, 100)
    }

    fun updateSensorRotation(degrees: Int) {
        sensorRotationDegrees = ((degrees % 360) + 360) % 360
        needsReset = true
    }

    fun resetBackground() {
        needsReset = true
    }

    fun analyzeFrame(image: Image): ZoneEnergyResult {
        val plane = image.planes[0]
        return analyzeInternal(
            width = image.width,
            height = image.height,
            timestampNs = image.timestamp,
            readPixel = { x, y ->
                val offset = y * plane.rowStride + x * plane.pixelStride
                val buf: ByteBuffer = plane.buffer
                if (offset in 0 until buf.limit()) buf.get(offset).toInt() and 0xFF else 0
            }
        )
    }

    fun analyzeLumaBytes(luma: ByteArray, width: Int, height: Int, timestampNs: Long): ZoneEnergyResult {
        return analyzeInternal(
            width = width,
            height = height,
            timestampNs = timestampNs,
            readPixel = { x, y ->
                val offset = y * width + x
                if (offset in luma.indices) luma[offset].toInt() and 0xFF else 0
            }
        )
    }

    private inline fun analyzeInternal(
        width: Int,
        height: Int,
        timestampNs: Long,
        readPixel: (x: Int, y: Int) -> Int
    ): ZoneEnergyResult {
        val cfg = zoneConfig
        if (width != lastWidth || height != lastHeight || needsReset) {
            lastWidth = width
            lastHeight = height
            warmupFrames = 10
            needsReset = false
        }

        val normalizedSens = sensitivity / 100f
        val pixelDiffThreshold = (36f - normalizedSens * 24f).toInt().coerceIn(8, 36)
        val clusterTriggerThreshold = (48f - normalizedSens * 30f).toInt().coerceIn(12, 48).toFloat()

        val primarySamples = 8
        val crossSamples = 40
        val totalSamples = primarySamples * crossSamples

        if (prevZone1.size != totalSamples) {
            prevZone1 = IntArray(totalSamples)
            prevZone2 = IntArray(totalSamples)
            warmupFrames = 10
        }

        val halfThick = cfg.bandThickness.coerceIn(0.02f, 0.24f) / 2f
        val len = cfg.bandLength.coerceIn(0.20f, 0.96f)
        val crossStart: Float
        val crossEnd: Float
        if (cfg.orientation == ZoneOrientation.VERTICAL_BANDS) {
            // Keep top edge anchored at 0.08f to match ZoneOverlayView 1:1.
            crossStart = 0.08f
            crossEnd = (crossStart + len).coerceIn(crossStart + 0.05f, 1.0f)
        } else {
            val halfLen = len / 2f
            crossStart = (0.5f - halfLen).coerceIn(0f, 1f)
            crossEnd = (0.5f + halfLen).coerceIn(0f, 1f)
        }
        val z1Start = (cfg.zone1Pos - halfThick).coerceIn(0f, 1f)
        val z1End = (cfg.zone1Pos + halfThick).coerceIn(0f, 1f)
        val z2Start = (cfg.zone2Pos - halfThick).coerceIn(0f, 1f)
        val z2End = (cfg.zone2Pos + halfThick).coerceIn(0f, 1f)

        val isWarmup = warmupFrames > 0

        val (energy1, activeRatio1) = computeZoneTopKEnergy(
            width = width,
            height = height,
            primaryStart = z1Start,
            primaryEnd = z1End,
            crossStart = crossStart,
            crossEnd = crossEnd,
            orientation = cfg.orientation,
            primarySamples = primarySamples,
            crossSamples = crossSamples,
            prevLuma = prevZone1,
            topBuffer = topBuffer1,
            pixelThreshold = pixelDiffThreshold,
            isWarmup = isWarmup,
            readPixel = readPixel
        )

        val (energy2, activeRatio2) = computeZoneTopKEnergy(
            width = width,
            height = height,
            primaryStart = z2Start,
            primaryEnd = z2End,
            crossStart = crossStart,
            crossEnd = crossEnd,
            orientation = cfg.orientation,
            primarySamples = primarySamples,
            crossSamples = crossSamples,
            prevLuma = prevZone2,
            topBuffer = topBuffer2,
            pixelThreshold = pixelDiffThreshold,
            isWarmup = isWarmup,
            readPixel = readPixel
        )

        if (isWarmup) {
            warmupFrames--
            return ZoneEnergyResult(0f, 0f, false, false, timestampNs)
        }

        // Camera-shake / global motion guard:
        // If >40% of BOTH zones jump at the same time (phone panning/shaking in hand), suppress triggers.
        val isGlobalShake = (activeRatio1 > 0.40f && activeRatio2 > 0.40f) ||
            (activeRatio1 > 0.65f) || (activeRatio2 > 0.65f)

        if (isGlobalShake) {
            return ZoneEnergyResult(
                zone1Energy = energy1,
                zone2Energy = energy2,
                zone1Triggered = false,
                zone2Triggered = false,
                timestampNs = timestampNs
            )
        }

        return ZoneEnergyResult(
            zone1Energy = energy1,
            zone2Energy = energy2,
            zone1Triggered = energy1 >= clusterTriggerThreshold,
            zone2Triggered = energy2 >= clusterTriggerThreshold,
            timestampNs = timestampNs
        )
    }

    private inline fun computeZoneTopKEnergy(
        width: Int,
        height: Int,
        primaryStart: Float,
        primaryEnd: Float,
        crossStart: Float,
        crossEnd: Float,
        orientation: ZoneOrientation,
        primarySamples: Int,
        crossSamples: Int,
        prevLuma: IntArray,
        topBuffer: IntArray,
        pixelThreshold: Int,
        isWarmup: Boolean,
        readPixel: (x: Int, y: Int) -> Int
    ): Pair<Float, Float> {
        topBuffer.fill(0)
        var minTopIdx = 0
        var minTopVal = 0
        var activeClusterCount = 0
        var idx = 0

        val primarySpan = max(0.005f, primaryEnd - primaryStart)
        val crossSpan = max(0.05f, crossEnd - crossStart)
        val total = primarySamples * crossSamples
        val rot = sensorRotationDegrees

        for (p in 0 until primarySamples) {
            val pNorm = primaryStart + (p + 0.5f) / primarySamples * primarySpan
            for (c in 0 until crossSamples) {
                val cNorm = crossStart + (c + 0.5f) / crossSamples * crossSpan

                val sx: Float
                val sy: Float
                if (orientation == ZoneOrientation.VERTICAL_BANDS) {
                    sx = pNorm
                    sy = cNorm
                } else {
                    sx = cNorm
                    sy = pNorm
                }

                val bxNorm: Float
                val byNorm: Float
                when (rot) {
                    90 -> {
                        bxNorm = sy
                        byNorm = 1f - sx
                    }
                    270 -> {
                        bxNorm = 1f - sy
                        byNorm = sx
                    }
                    180 -> {
                        bxNorm = 1f - sx
                        byNorm = 1f - sy
                    }
                    else -> {
                        bxNorm = sx
                        byNorm = sy
                    }
                }

                val x = (bxNorm * (width - 1)).toInt().coerceIn(0, width - 1)
                val y = (byNorm * (height - 1)).toInt().coerceIn(0, height - 1)

                val curr = readPixel(x, y)
                val prev = prevLuma[idx]
                prevLuma[idx] = curr
                idx++

                if (isWarmup) continue

                val diff = abs(curr - prev)
                if (diff >= pixelThreshold) {
                    activeClusterCount++
                    if (diff > minTopVal) {
                        topBuffer[minTopIdx] = diff
                        var newMinIdx = 0
                        var newMinVal = topBuffer[0]
                        for (k in 1 until topK) {
                            val v = topBuffer[k]
                            if (v < newMinVal) {
                                newMinVal = v
                                newMinIdx = k
                            }
                        }
                        minTopIdx = newMinIdx
                        minTopVal = newMinVal
                    }
                }
            }
        }

        if (isWarmup || activeClusterCount < 3) {
            return 0f to 0f
        }

        var sum = 0
        for (k in 0 until topK) {
            sum += topBuffer[k]
        }
        val avgTopK = sum.toFloat() / min(topK, activeClusterCount).toFloat()
        val activeRatio = activeClusterCount.toFloat() / total.toFloat()
        return avgTopK to activeRatio
    }
}
