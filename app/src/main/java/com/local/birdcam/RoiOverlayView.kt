package com.local.birdcam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * Draws the motion-trigger ROI on top of PreviewView.
 *
 * The ROI is expressed as fractions (0..1) of the UPRIGHT image, i.e. exactly what
 * the user sees. PreviewView runs with FIT_CENTER and the camera use cases share a
 * ViewPort of [contentAspect], so the visible camera image is a letterboxed
 * rectangle of that aspect centered in this view. We compute that rectangle here
 * and draw the ROI inside it. Never intercepts touches (tap-to-wake still works).
 */
class RoiOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var roiLeft = 0f
    private var roiTop = 0f
    private var roiWidth = 1f
    private var roiHeight = 1f

    // Upright content aspect (width / height): 16/9 landscape, 9/16 portrait.
    private var contentAspect = 16f / 9f

    private val density = resources.displayMetrics.density

    private val dimPaint = Paint().apply {
        color = 0x99000000.toInt()
        style = Paint.Style.FILL
    }
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF00E676.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
    }

    private val content = RectF()
    private val roi = RectF()

    init {
        isClickable = false
        isFocusable = false
    }

    fun setContentAspect(aspect: Float) {
        if (aspect > 0f && aspect != contentAspect) {
            contentAspect = aspect
            invalidate()
        }
    }

    fun setRoi(left: Float, top: Float, width: Float, height: Float) {
        roiLeft = left
        roiTop = top
        roiWidth = width
        roiHeight = height
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f) return

        // FIT_CENTER content rectangle.
        val cw: Float
        val ch: Float
        if (vw / vh > contentAspect) {
            ch = vh
            cw = vh * contentAspect
        } else {
            cw = vw
            ch = vw / contentAspect
        }
        val cl = (vw - cw) / 2f
        val ct = (vh - ch) / 2f
        content.set(cl, ct, cl + cw, ct + ch)

        val l = roiLeft.coerceIn(0f, 1f)
        val t = roiTop.coerceIn(0f, 1f)
        val r = (roiLeft + roiWidth).coerceIn(l, 1f)
        val b = (roiTop + roiHeight).coerceIn(t, 1f)
        roi.set(cl + l * cw, ct + t * ch, cl + r * cw, ct + b * ch)

        // Dim everything inside the camera image but outside the ROI.
        canvas.drawRect(content.left, content.top, content.right, roi.top, dimPaint)
        canvas.drawRect(content.left, roi.bottom, content.right, content.bottom, dimPaint)
        canvas.drawRect(content.left, roi.top, roi.left, roi.bottom, dimPaint)
        canvas.drawRect(roi.right, roi.top, content.right, roi.bottom, dimPaint)

        canvas.drawRect(roi, boxPaint)
    }
}
