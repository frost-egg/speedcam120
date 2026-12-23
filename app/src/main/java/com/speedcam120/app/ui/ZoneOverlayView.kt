
package com.speedcam120.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.speedcam120.app.model.ZoneConfig
import com.speedcam120.app.model.ZoneOrientation
import kotlin.math.abs
import kotlin.math.min

/**
 * Interactive translucent overlay rendering draggable Zone 1 and Zone 2 trigger bands,
 * live energy pulse feedback, drag handles, and distance measurement indicator.
 */
class ZoneOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var zoneConfig: ZoneConfig = ZoneConfig()
        set(value) {
            field = value
            invalidate()
        }

    var distanceMeters: Double = 2.0
        set(value) {
            field = value
            invalidate()
        }

    var onZoneConfigChanged: ((ZoneConfig) -> Unit)? = null

    private var activeDragZone: Int = 0 // 0 = none, 1 = Zone 1, 2 = Zone 2
    private var zone1FlashAlpha = 0f
    private var zone2FlashAlpha = 0f
    private var zone1Energy = 0f
    private var zone2Energy = 0f

    private val zone1FillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val zone2FillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val zone1StrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00E5FF")
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }
    private val zone2StrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF9100")
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 36f
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }
    private val distanceLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#AAFFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = 3f
        pathEffect = DashPathEffect(floatArrayOf(16f, 12f), 0f)
    }
    private val distanceBadgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CC111827")
        style = Paint.Style.FILL
    }
    private val distanceTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 34f
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }

    private val rect1 = RectF()
    private val rect2 = RectF()
    private val badgeRect = RectF()

    fun flashZone(zoneNumber: Int) {
        if (zoneNumber == 1) zone1FlashAlpha = 1f
        if (zoneNumber == 2) zone2FlashAlpha = 1f
        postInvalidateOnAnimation()
    }

    fun updateEnergy(e1: Float, e2: Float) {
        zone1Energy = (e1 / 80f).coerceIn(0f, 1f)
        zone2Energy = (e2 / 80f).coerceIn(0f, 1f)
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val cfg = zoneConfig
        val halfThick = cfg.bandThickness.coerceIn(0.02f, 0.24f) / 2f
        val len = cfg.bandLength.coerceIn(0.20f, 0.96f)

        if (cfg.orientation == ZoneOrientation.VERTICAL_BANDS) {
            // Anchor top edge at 0.08f and move only the bottom edge upward as height decreases.
            val crossStart = 0.08f
            val crossEnd = (crossStart + len).coerceIn(crossStart + 0.05f, 1.0f)
            val top = h * crossStart
            val bottom = h * crossEnd
            rect1.set(w * (cfg.zone1Pos - halfThick), top, w * (cfg.zone1Pos + halfThick), bottom)
            rect2.set(w * (cfg.zone2Pos - halfThick), top, w * (cfg.zone2Pos + halfThick), bottom)
        } else {
            val halfLen = len / 2f
            val crossStart = (0.5f - halfLen).coerceIn(0f, 1f)
            val crossEnd = (0.5f + halfLen).coerceIn(0f, 1f)
            val left = w * crossStart
            val right = w * crossEnd
            rect1.set(left, h * (cfg.zone1Pos - halfThick), right, h * (cfg.zone1Pos + halfThick))
            rect2.set(left, h * (cfg.zone2Pos - halfThick), right, h * (cfg.zone2Pos + halfThick))
        }

        // Decay flash smoothly
        if (zone1FlashAlpha > 0f) zone1FlashAlpha = (zone1FlashAlpha - 0.06f).coerceAtLeast(0f)
        if (zone2FlashAlpha > 0f) zone2FlashAlpha = (zone2FlashAlpha - 0.06f).coerceAtLeast(0f)

        val alpha1 = (48 + (zone1Energy * 70) + (zone1FlashAlpha * 110)).toInt().coerceIn(48, 220)
        val alpha2 = (48 + (zone2Energy * 70) + (zone2FlashAlpha * 110)).toInt().coerceIn(48, 220)

        zone1FillPaint.color = Color.argb(alpha1, 0, 229, 255)
        zone2FillPaint.color = Color.argb(alpha2, 255, 145, 0)

        canvas.drawRoundRect(rect1, 16f, 16f, zone1FillPaint)
        canvas.drawRoundRect(rect1, 16f, 16f, zone1StrokePaint)

        canvas.drawRoundRect(rect2, 16f, 16f, zone2FillPaint)
        canvas.drawRoundRect(rect2, 16f, 16f, zone2StrokePaint)

        // Draw distance connector line between Zone 1 and Zone 2 centers
        val c1x = rect1.centerX()
        val c1y = rect1.centerY()
        val c2x = rect2.centerX()
        val c2y = rect2.centerY()
        canvas.drawLine(c1x, c1y, c2x, c2y, distanceLinePaint)

        // Distance label badge at midpoint
        val midX = (c1x + c2x) / 2f
        val midY = (c1y + c2y) / 2f
        val distText = String.format("%.1f m", distanceMeters)
        val textW = distanceTextPaint.measureText(distText)
        badgeRect.set(midX - textW / 2f - 22f, midY - 30f, midX + textW / 2f + 22f, midY + 24f)
        canvas.drawRoundRect(badgeRect, 24f, 24f, distanceBadgePaint)
        canvas.drawText(distText, midX, midY + 10f, distanceTextPaint)

        // Draw drag handles & zone labels
        drawZoneHandleAndLabel(canvas, rect1, "Z1", Color.parseColor("#00E5FF"), cfg.orientation)
        drawZoneHandleAndLabel(canvas, rect2, "Z2", Color.parseColor("#FF9100"), cfg.orientation)

        if (zone1FlashAlpha > 0f || zone2FlashAlpha > 0f) {
            postInvalidateOnAnimation()
        }
    }

    private fun drawZoneHandleAndLabel(
        canvas: Canvas,
        rect: RectF,
        label: String,
        accentColor: Int,
        orientation: ZoneOrientation
    ) {
        handlePaint.color = accentColor
        val cx = rect.centerX()
        val cy = rect.centerY()

        // Pill badge label
        canvas.drawRoundRect(cx - 42f, cy - 30f, cx + 42f, cy + 28f, 22f, 22f, distanceBadgePaint)
        canvas.drawText(label, cx, cy + 12f, labelPaint)

        // End drag knob dots
        if (orientation == ZoneOrientation.VERTICAL_BANDS) {
            val inset = min(28f, rect.height() * 0.25f)
            canvas.drawCircle(cx, rect.top + inset, 14f, handlePaint)
            canvas.drawCircle(cx, rect.bottom - inset, 14f, handlePaint)
        } else {
            val inset = min(28f, rect.width() * 0.25f)
            canvas.drawCircle(rect.left + inset, cy, 14f, handlePaint)
            canvas.drawCircle(rect.right - inset, cy, 14f, handlePaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val w = width.toFloat().coerceAtLeast(1f)
        val h = height.toFloat().coerceAtLeast(1f)
        val cfg = zoneConfig
        val norm = if (cfg.orientation == ZoneOrientation.VERTICAL_BANDS) {
            event.x / w
        } else {
            event.y / h
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val d1 = abs(norm - cfg.zone1Pos)
                val d2 = abs(norm - cfg.zone2Pos)
                val hitRadius = (cfg.bandThickness / 2f) + 0.06f
                activeDragZone = when {
                    d1 <= d2 && d1 <= hitRadius -> 1
                    d2 < d1 && d2 <= hitRadius -> 2
                    else -> 0
                }
                return activeDragZone != 0
            }

            MotionEvent.ACTION_MOVE -> {
                if (activeDragZone == 0) return false
                val clamped = norm.coerceIn(0.08f, 0.92f)
                val updated = if (activeDragZone == 1) {
                    cfg.copy(zone1Pos = clamped)
                } else {
                    cfg.copy(zone2Pos = clamped)
                }
                zoneConfig = updated
                onZoneConfigChanged?.invoke(updated)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val wasDragging = activeDragZone != 0
                activeDragZone = 0
                return wasDragging
            }
        }
        return super.onTouchEvent(event)
    }
}
