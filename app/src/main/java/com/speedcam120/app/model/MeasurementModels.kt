package com.speedcam120.app.model

enum class ZoneOrientation {
    /** Left/Right vertical bands for balls moving horizontally across the screen. */
    VERTICAL_BANDS,

    /** Top/Bottom horizontal bands for balls moving vertically across the screen. */
    HORIZONTAL_BANDS
}

enum class DetectionState {
    IDLE,
    ARMED_WAIT_ZONE2,
    ARMED_WAIT_ZONE1,
    COOLDOWN
}

data class ZoneConfig(
    val zone1Pos: Float = 0.22f,
    val zone2Pos: Float = 0.78f,
    val bandThickness: Float = 0.08f,
    val bandLength: Float = 0.84f,
    val orientation: ZoneOrientation = ZoneOrientation.VERTICAL_BANDS
)

data class SpeedMeasurement(
    val id: Long,
    val speedKmh: Double,
    val deltaMs: Double,
    val distanceMeters: Double,
    val directionLabel: String,
    val fpsAtCapture: Int,
    val recordedAtMillis: Long
)

data class CameraModeInfo(
    val cameraId: String,
    val width: Int,
    val height: Int,
    val targetFpsMin: Int,
    val targetFpsMax: Int,
    val isHighSpeedSession: Boolean,
    val supportedHighSpeedSummary: String,
    val supportedStandardSummary: String
)

data class ZoneEnergyResult(
    val zone1Energy: Float,
    val zone2Energy: Float,
    val zone1Triggered: Boolean,
    val zone2Triggered: Boolean,
    val timestampNs: Long
)
