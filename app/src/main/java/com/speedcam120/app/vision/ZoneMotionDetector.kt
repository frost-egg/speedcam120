package com.speedcam120.app.vision

import android.media.Image
import com.speedcam120.app.model.ZoneConfig
import com.speedcam120.app.model.ZoneEnergyResult
import com.speedcam120.app.model.ZoneOrientation
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Ultra-fast luminance (Y-plane) zone motion detector designed for 120/240fps Camera2 frames.
 * - Zero RGB conversion.
 * - Evaluates ONLY pixels inside Zone 1 and Zone 2 ROIs.
 * - Uses Top-K cluster energy diff to reject single-pixel sensor noise.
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
        val width = image.width
        val height = image.height
        val timestampNs = image.timestamp
        val plane = image.planes[0]
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride

        val cfg = zoneConfig
        if (width != lastWidth || height != lastHeight || needsReset) {
            lastWidth = width
            lastHeight = height
            warmupFrames = 10
            needsReset = false
        }

        // Convert sensitivity (1..100) to pixel luminance delta threshold and zone cluster threshold.
        val normalizedSens = sensitivity / 100f
        val pixelDiffThreshold = (36f - normalizedSens * 24f).toInt().coerceIn(8, 36)
        val clusterTriggerThreshold = (48f - normalizedSens * 30f).coerceIn(12f, 48f)

        // Coarse grid inside each zone (keeps analysis < 0.2ms even on 1280x720 at 240fps).
        val primarySamples = 8
        val crossSamples = 40
        val totalSamples = primarySamples * crossSamples

        if (prevZone1.size != totalSamples) {
            prevZone1 = IntArray(totalSamples)
            prevZone2 = IntArray(totalSamples)
            warmupFrames = 10
        }

        val halfThick = cfg.bandThickness / 2f
        val z1Start = (cfg.zone1Pos - halfThick).coerceIn(0f, 1f)
        val z1End = (cfg.zone1Pos + halfThick).coerceIn(0f, 1f)
        val z2Start = (cfg.zone2Pos - halfThick).coerceIn(0f, 1f)
        val z2End = (cfg.zone2Pos + halfThick).coerceIn(0f, 1f)

        val energy1 = computeZoneTopKEnergy(
            buffer = buffer,
            width = width,
            height = height,
            rowStride = rowStride,
            pixelStride = pixelStride,
            primaryStart = z1Start,
            primaryEnd = z1End,
            orientation = cfg.orientation,
            primarySamples = primarySamples,
            crossSamples = crossSamples,
            prevLuma = prevZone1,
            topBuffer = topBuffer1,
            pixelThreshold = pixelDiffThreshold,
            isWarmup = warmupFrames > 0
        )

        val energy2 = computeZoneTopKEnergy(
            buffer = buffer,
            width = width,
            height = height,
            rowStride = rowStride,
            pixelStride = pixelStride,
            primaryStart = z2Start,
            primaryEnd = z2End,
            orientation = cfg.orientation,
            primarySamples = primarySamples,
            crossSamples = crossSamples,
            prevLuma = prevZone2,
            topBuffer = topBuffer2,
            pixelThreshold = pixelDiffThreshold,
            isWarmup = warmupFrames > 0
        )

        if (warmupFrames > 0) {
            warmupFrames--
            return ZoneEnergyResult(
                zone1Energy = 0f,
                zone2Energy = 0f,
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

    private fun computeZoneTopKEnergy(
        buffer: java.nio.ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        primaryStart: Float,
        primaryEnd: Float,
        orientation: ZoneOrientation,
        primarySamples: Int,
        crossSamples: Int,
        prevLuma: IntArray,
        topBuffer: IntArray,
        pixelThreshold: Int,
        isWarmup: Boolean
    ): Float {
        topBuffer.fill(0)
        var minTopIdx = 0
        var minTopVal = 0
        var activeClusterCount = 0
        var idx = 0

        val crossStart = 0.08f
        val crossEnd = 0.92f
        val primarySpan = max(0.005f, primaryEnd - primaryStart)
        val crossSpan = crossEnd - crossStart

        val maxLimit = buffer.limit()
        val rot = sensorRotationDegrees

        for (p in 0 until primarySamples) {
            val pNorm = primaryStart + (p + 0.5f) / primarySamples * primarySpan
            for (c in 0 until crossSamples) {
                val cNorm = crossStart + (c + 0.5f) / crossSamples * crossSpan

                // Screen-normalized coordinates (0..1) in portrait UI.
                val sx: Float
                val sy: Float
                if (orientation == ZoneOrientation.VERTICAL_BANDS) {
                    sx = pNorm
                    sy = cNorm
                } else {
                    sx = cNorm
                    sy = pNorm
                }

                // Map portrait screen (sx, sy) -> camera sensor buffer (bx, by).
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
                val offset = y * rowStride + x * pixelStride

                if (offset < 0 || offset >= maxLimit) {
                    idx++
                    continue
                }

                val curr = buffer.get(offset).toInt() and 0xFF
                val prev = prevLuma[idx]
                prevLuma[idx] = curr
                idx++

                if (isWarmup) continue

                val diff = abs(curr - prev)
                if (diff >= pixelThreshold) {
                    activeClusterCount++
                    if (diff > minTopVal) {
                        topBuffer[minTopIdx] = diff
                        // Recompute current minimum in topK buffer (K=16, tiny fixed loop).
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
            return 0f
        }

        var sum = 0
        for (k in 0 until topK) {
            sum += topBuffer[k]
        }
        return sum.toFloat() / min(topK, activeClusterCount).toFloat()
    }
}
