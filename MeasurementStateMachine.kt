package com.speedcam120.app.vision

import com.speedcam120.app.model.DetectionState
import com.speedcam120.app.model.SpeedMeasurement
import com.speedcam120.app.model.ZoneEnergyResult
import kotlin.math.abs

/**
 * Bidirectional Zone 1 <-> Zone 2 speed measurement state machine using hardware nanosecond timestamps.
 * Includes camera-shake suppression (simultaneous zone jumps & 1-frame 30fps false spikes).
 */
class MeasurementStateMachine(
    private val onZoneTriggered: (zoneNumber: Int, timestampNs: Long) -> Unit,
    private val onSpeedMeasured: (SpeedMeasurement) -> Unit,
    private val onStateChanged: (DetectionState) -> Unit
) {

    @Volatile
    private var distanceMeters: Double = 2.0

    @Volatile
    private var currentFps: Int = 120

    private var state: DetectionState = DetectionState.IDLE
    private var firstTriggerNs: Long = 0L
    private var cooldownUntilNs: Long = 0L
    private var nextId: Long = 1L

    private val timeoutNs = 2_500_000_000L   // 2.5 seconds max flight time
    private val cooldownNs = 700_000_000L    // 0.7 seconds lockout after measurement
    private val minDeltaSec = 0.008          // 8ms floor (prevents impossible spikes)
    private val minSpeedKmh = 3.0
    private val maxSpeedKmh = 260.0

    fun setDistanceMeters(meters: Double) {
        distanceMeters = meters.coerceIn(0.2, 50.0)
    }

    fun setCurrentFps(fps: Int) {
        currentFps = fps.coerceAtLeast(1)
    }

    fun reset() {
        firstTriggerNs = 0L
        cooldownUntilNs = 0L
        transition(DetectionState.IDLE)
    }

    fun process(result: ZoneEnergyResult) {
        val nowNs = result.timestampNs

        // Simultaneous trigger across BOTH zones = camera shake or sudden lighting flash -> cancel/suppress.
        if (result.zone1Triggered && result.zone2Triggered) {
            firstTriggerNs = 0L
            cooldownUntilNs = nowNs + 250_000_000L
            transition(DetectionState.COOLDOWN)
            return
        }

        when (state) {
            DetectionState.COOLDOWN -> {
                if (nowNs >= cooldownUntilNs) {
                    transition(DetectionState.IDLE)
                }
            }

            DetectionState.IDLE -> {
                if (result.zone1Triggered) {
                    firstTriggerNs = nowNs
                    onZoneTriggered(1, nowNs)
                    transition(DetectionState.ARMED_WAIT_ZONE2)
                } else if (result.zone2Triggered) {
                    firstTriggerNs = nowNs
                    onZoneTriggered(2, nowNs)
                    transition(DetectionState.ARMED_WAIT_ZONE1)
                }
            }

            DetectionState.ARMED_WAIT_ZONE2 -> {
                if (nowNs - firstTriggerNs > timeoutNs) {
                    firstTriggerNs = 0L
                    transition(DetectionState.IDLE)
                    return
                }
                if (result.zone2Triggered) {
                    completeMeasurement(firstTriggerNs, nowNs, "Z1 → Z2", 2)
                }
            }

            DetectionState.ARMED_WAIT_ZONE1 -> {
                if (nowNs - firstTriggerNs > timeoutNs) {
                    firstTriggerNs = 0L
                    transition(DetectionState.IDLE)
                    return
                }
                if (result.zone1Triggered) {
                    completeMeasurement(firstTriggerNs, nowNs, "Z2 → Z1", 1)
                }
            }
        }
    }

    private fun completeMeasurement(t1Ns: Long, t2Ns: Long, direction: String, endZone: Int) {
        val dtSec = abs(t2Ns - t1Ns) / 1_000_000_000.0
        // Ignore single-frame jumps caused by hand shake at low FPS (e.g. 33.3ms at 30fps = 216 km/h at 2m).
        val framePeriodSec = 1.0 / currentFps.coerceAtLeast(1)
        val minAdaptiveDeltaSec = maxOf(minDeltaSec, framePeriodSec * 1.5)
        if (dtSec < minAdaptiveDeltaSec) {
            firstTriggerNs = 0L
            transition(DetectionState.IDLE)
            return
        }

        val speedKmh = (distanceMeters / dtSec) * 3.6
        if (speedKmh in minSpeedKmh..maxSpeedKmh) {
            onZoneTriggered(endZone, t2Ns)
            val measurement = SpeedMeasurement(
                id = nextId++,
                speedKmh = speedKmh,
                deltaMs = dtSec * 1000.0,
                distanceMeters = distanceMeters,
                directionLabel = direction,
                fpsAtCapture = currentFps,
                recordedAtMillis = System.currentTimeMillis()
            )
            onSpeedMeasured(measurement)
            cooldownUntilNs = t2Ns + cooldownNs
            firstTriggerNs = 0L
            transition(DetectionState.COOLDOWN)
        } else {
            firstTriggerNs = 0L
            transition(DetectionState.IDLE)
        }
    }

    private fun transition(newState: DetectionState) {
        if (state != newState) {
            state = newState
            onStateChanged(newState)
        }
    }
}
