package com.speedcam120.app

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.speedcam120.app.audio.SpeedAnnouncer
import com.speedcam120.app.camera.HighSpeedCameraController
import com.speedcam120.app.databinding.ActivityMainBinding
import com.speedcam120.app.model.CameraModeInfo
import com.speedcam120.app.model.DetectionState
import com.speedcam120.app.model.SpeedMeasurement
import com.speedcam120.app.model.ZoneConfig
import com.speedcam120.app.model.ZoneOrientation
import com.speedcam120.app.vision.MeasurementStateMachine
import com.speedcam120.app.vision.ZoneMotionDetector
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var cameraController: HighSpeedCameraController
    private lateinit var motionDetector: ZoneMotionDetector
    private lateinit var stateMachine: MeasurementStateMachine
    private lateinit var announcer: SpeedAnnouncer

    private val history = ArrayDeque<SpeedMeasurement>()
    private var lastEnergyUiUpdateMs = 0L
    private var isSettingsExpanded = true
    private var latestCameraMode: CameraModeInfo? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            tryOpenCameraIfReady()
        } else {
            binding.tvStatusHint.text = "카메라 권한이 필요합니다"
            Toast.makeText(this, "구속 측정을 위해 카메라 권한을 허용해 주세요.", Toast.LENGTH_LONG).show()
        }
    }

    private val surfaceListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            tryOpenCameraIfReady()
        }

        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}

        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
            cameraController.closeCamera()
            return true
        }

        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        announcer = SpeedAnnouncer(this)
        motionDetector = ZoneMotionDetector()

        stateMachine = MeasurementStateMachine(
            onZoneTriggered = { zoneNumber, _ ->
                runOnUiThread {
                    binding.zoneOverlay.flashZone(zoneNumber)
                    announcer.playStartTick()
                }
            },
            onSpeedMeasured = { measurement ->
                runOnUiThread {
                    handleNewMeasurement(measurement)
                }
            },
            onStateChanged = { state ->
                runOnUiThread {
                    updateStatusHint(state)
                }
            }
        )

        cameraController = HighSpeedCameraController(
            context = this,
            onFrameAvailable = { image ->
                val result = motionDetector.analyzeFrame(image)
                stateMachine.process(result)

                // Throttle overlay energy pulses to ~20Hz so UI stays effortless.
                val now = System.currentTimeMillis()
                if (now - lastEnergyUiUpdateMs >= 50L) {
                    lastEnergyUiUpdateMs = now
                    binding.zoneOverlay.updateEnergy(result.zone1Energy, result.zone2Energy)
                }
            },
            onFpsUpdated = { fps ->
                stateMachine.setCurrentFps(fps)
                runOnUiThread {
                    val mode = latestCameraMode
                    val modeTag = if (mode?.isHighSpeedSession == true) "HS" else "STD"
                    val target = mode?.targetFpsMax ?: fps
                    binding.tvFpsBadge.text = "$modeTag ${fps}fps / 목표 ${target}"
                }
            },
            onModeInfoReady = { info ->
                latestCameraMode = info
                runOnUiThread {
                    binding.textureView.setCameraBufferSize(info.width, info.height)
                    val modeLabel = if (info.isHighSpeedSession) {
                        "고속 ${info.targetFpsMax}fps"
                    } else {
                        "일반 ${info.targetFpsMax}fps"
                    }
                    binding.tvFpsBadge.text = "$modeLabel · ${info.width}×${info.height}"
                    binding.tvDiagnostic.text =
                        "지원 고속: ${info.supportedHighSpeedSummary} | 일반: ${info.supportedStandardSummary}"
                }
            },
            onSensorOrientation = { degrees ->
                motionDetector.updateSensorRotation(degrees)
            },
            onError = { message ->
                runOnUiThread {
                    binding.tvStatusHint.text = message
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                }
            }
        )

        setupUiControls()
        binding.textureView.surfaceTextureListener = surfaceListener
    }

    override fun onResume() {
        super.onResume()
        cameraController.startBackgroundThread()
        if (binding.textureView.isAvailable) {
            tryOpenCameraIfReady()
        } else {
            binding.textureView.surfaceTextureListener = surfaceListener
        }
    }

    override fun onPause() {
        cameraController.closeCamera()
        cameraController.stopBackgroundThread()
        super.onPause()
    }

    override fun onDestroy() {
        announcer.release()
        super.onDestroy()
    }

    private fun tryOpenCameraIfReady() {
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

        if (!granted) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
            return
        }

        val texture = binding.textureView.surfaceTexture ?: return
        cameraController.openCamera(texture)
    }

    private fun setupUiControls() {
        // Sync initial overlay -> detector
        val initialConfig = ZoneConfig(
            zone1Pos = 0.22f,
            zone2Pos = 0.78f,
            bandThickness = 0.08f,
            orientation = ZoneOrientation.VERTICAL_BANDS
        )
        binding.zoneOverlay.zoneConfig = initialConfig
        motionDetector.updateZoneConfig(initialConfig)

        binding.zoneOverlay.onZoneConfigChanged = { updated ->
            motionDetector.updateZoneConfig(updated)
        }

        // Distance slider: progress 0..195 -> 0.5m .. 20.0m (step 0.1m)
        binding.seekDistance.max = 195
        binding.seekDistance.progress = 15 // default 2.0m
        updateDistanceValue(2.0)

        binding.seekDistance.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val meters = 0.5 + progress * 0.1
                updateDistanceValue(meters)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // Sensitivity slider: progress 0..99 -> 1..100
        binding.seekSensitivity.max = 99
        binding.seekSensitivity.progress = 59 // default 60
        updateSensitivityValue(60)

        binding.seekSensitivity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                updateSensitivityValue(progress + 1)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // Orientation toggle (vertical bands vs horizontal bands)
        binding.btnOrientation.setOnClickListener {
            val curr = binding.zoneOverlay.zoneConfig
            val nextOrientation = if (curr.orientation == ZoneOrientation.VERTICAL_BANDS) {
                ZoneOrientation.HORIZONTAL_BANDS
            } else {
                ZoneOrientation.VERTICAL_BANDS
            }
            val updated = curr.copy(orientation = nextOrientation)
            binding.zoneOverlay.zoneConfig = updated
            motionDetector.updateZoneConfig(updated)
            binding.btnOrientation.text = if (nextOrientation == ZoneOrientation.VERTICAL_BANDS) {
                "좌↔우"
            } else {
                "상↕하"
            }
        }

        // Voice / TTS toggle
        binding.btnVoiceToggle.setOnClickListener {
            val next = !announcer.isVoiceEnabled
            announcer.isVoiceEnabled = next
            announcer.isBeepEnabled = next
            binding.btnVoiceToggle.text = if (next) "🔊 음성 ON" else "🔇 음성 OFF"
            binding.btnVoiceToggle.alpha = if (next) 1.0f else 0.65f
        }

        // Reset button
        binding.btnReset.setOnClickListener {
            stateMachine.reset()
            motionDetector.resetBackground()
            binding.tvSpeedValue.text = "--.-"
            binding.tvDeltaInfo.text = "측정 대기 중"
            updateStatusHint(DetectionState.IDLE)
        }

        // Collapse/expand bottom control panel
        binding.btnToggleControls.setOnClickListener {
            isSettingsExpanded = !isSettingsExpanded
            binding.panelControlsBody.visibility = if (isSettingsExpanded) View.VISIBLE else View.GONE
            binding.btnToggleControls.text = if (isSettingsExpanded) "설정 접기 ▼" else "설정 열기 ▲"
        }
    }

    private fun updateDistanceValue(meters: Double) {
        stateMachine.setDistanceMeters(meters)
        binding.zoneOverlay.distanceMeters = meters
        binding.tvDistanceValue.text = String.format(Locale.US, "%.1f m", meters)
    }

    private fun updateSensitivityValue(value: Int) {
        motionDetector.updateSensitivity(value)
        binding.tvSensitivityValue.text = "$value"
    }

    private fun updateStatusHint(state: DetectionState) {
        binding.tvStatusHint.text = when (state) {
            DetectionState.IDLE -> "Z1 또는 Z2 통과 대기 중"
            DetectionState.ARMED_WAIT_ZONE2 -> "Z1 감지됨 → Z2 통과 대기"
            DetectionState.ARMED_WAIT_ZONE1 -> "Z2 감지됨 → Z1 통과 대기"
            DetectionState.COOLDOWN -> "측정 완료 (재대기 중)"
        }
    }

    private fun handleNewMeasurement(measurement: SpeedMeasurement) {
        binding.tvSpeedValue.text = String.format(Locale.US, "%.1f", measurement.speedKmh)
        binding.tvDeltaInfo.text = String.format(
            Locale.US,
            "%s · %.1f ms · %.1fm · %dfps",
            measurement.directionLabel,
            measurement.deltaMs,
            measurement.distanceMeters,
            measurement.fpsAtCapture
        )

        announcer.playMeasureChime()
        announcer.speakSpeedKmh(measurement.speedKmh)

        history.addFirst(measurement)
        while (history.size > 6) {
            history.removeLast()
        }
        renderHistory()
    }

    private fun renderHistory() {
        if (history.isEmpty()) {
            binding.tvHistory.text = "최근 기록 없음"
            return
        }
        val text = history.joinToString("   |   ") { m ->
            String.format(Locale.US, "%.1f km/h", m.speedKmh)
        }
        binding.tvHistory.text = "최근: $text"
    }
}
