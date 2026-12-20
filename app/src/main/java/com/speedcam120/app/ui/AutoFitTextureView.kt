package com.speedcam120.app.ui

import android.content.Context
import android.graphics.Matrix
import android.util.AttributeSet
import android.view.TextureView
import kotlin.math.max

/**
 * Full-bleed center-crop TextureView that preserves camera aspect ratio without distortion.
 */
class AutoFitTextureView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : TextureView(context, attrs, defStyleAttr) {

    private var bufferWidth = 0
    private var bufferHeight = 0

    fun setCameraBufferSize(width: Int, height: Int) {
        bufferWidth = width
        bufferHeight = height
        post { applyCenterCropTransform() }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyCenterCropTransform()
    }

    private fun applyCenterCropTransform() {
        if (width == 0 || height == 0 || bufferWidth == 0 || bufferHeight == 0) return

        val viewW = width.toFloat()
        val viewH = height.toFloat()

        // In portrait mode, sensor buffer is rotated 90 degrees relative to screen.
        val contentW = bufferHeight.toFloat()
        val contentH = bufferWidth.toFloat()

        val scale = max(viewW / contentW, viewH / contentH)
        val scaledW = contentW * scale
        val scaledH = contentH * scale

        val matrix = Matrix()
        matrix.setScale(scaledW / viewW, scaledH / viewH, viewW / 2f, viewH / 2f)
        setTransform(matrix)
    }
}
