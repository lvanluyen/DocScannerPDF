package com.example.docscannerpdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView
import kotlin.math.min

class ZoomableImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatImageView(context, attrs, defStyleAttr) {

    private val drawMatrix = Matrix()
    private val matrixValues = FloatArray(9)

    private var fitScale = 1f
    private val maxZoomMultiplier = 5f

    private var lastX = 0f
    private var lastY = 0f
    private var isDragging = false

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val currentScale = getCurrentScale()
                if (currentScale <= 0f) return false

                val minScale = fitScale
                val maxScale = fitScale * maxZoomMultiplier
                val targetScale = (currentScale * detector.scaleFactor).coerceIn(minScale, maxScale)
                val factor = targetScale / currentScale

                drawMatrix.postScale(factor, factor, detector.focusX, detector.focusY)
                fixTranslation()
                imageMatrix = drawMatrix
                return true
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                val currentScale = getCurrentScale()
                if (currentScale > fitScale * 1.15f) {
                    fitToScreen()
                } else {
                    val targetScale = fitScale * 2.5f
                    val factor = targetScale / currentScale
                    drawMatrix.postScale(factor, factor, e.x, e.y)
                    fixTranslation()
                    imageMatrix = drawMatrix
                }
                return true
            }
        }
    )

    init {
        scaleType = ScaleType.MATRIX
    }

    override fun setImageBitmap(bm: Bitmap?) {
        super.setImageBitmap(bm)
        if (bm == null) {
            drawMatrix.reset()
            imageMatrix = drawMatrix
        } else if (width > 0 && height > 0) {
            fitToScreen()
        } else {
            post { fitToScreen() }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0 && drawable != null) {
            fitToScreen()
        }
    }

    override fun performClick(): Boolean {
        return super.performClick()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (drawable == null) return false

        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = event.x
                lastY = event.y
                isDragging = true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                isDragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (
                    isDragging &&
                    !scaleDetector.isInProgress &&
                    event.pointerCount == 1 &&
                    getCurrentScale() > fitScale * 1.02f
                ) {
                    val dx = event.x - lastX
                    val dy = event.y - lastY
                    drawMatrix.postTranslate(dx, dy)
                    fixTranslation()
                    imageMatrix = drawMatrix
                    lastX = event.x
                    lastY = event.y
                }
            }
            MotionEvent.ACTION_UP -> {
                isDragging = false
                performClick()
            }
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                isDragging = false
            }
        }
        return true
    }

    fun fitToScreen() {
        val d = drawable ?: return
        val vw = width.toFloat()
        val vh = height.toFloat()
        val dw = d.intrinsicWidth.toFloat()
        val dh = d.intrinsicHeight.toFloat()
        if (vw <= 0f || vh <= 0f || dw <= 0f || dh <= 0f) return

        fitScale = min(vw / dw, vh / dh)
        val dx = (vw - dw * fitScale) / 2f
        val dy = (vh - dh * fitScale) / 2f

        drawMatrix.reset()
        drawMatrix.postScale(fitScale, fitScale)
        drawMatrix.postTranslate(dx, dy)
        imageMatrix = drawMatrix
    }

    private fun getCurrentScale(): Float {
        drawMatrix.getValues(matrixValues)
        return matrixValues[Matrix.MSCALE_X]
    }

    private fun fixTranslation() {
        val d = drawable ?: return
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f) return

        drawMatrix.getValues(matrixValues)
        val scale = matrixValues[Matrix.MSCALE_X]
        val transX = matrixValues[Matrix.MTRANS_X]
        val transY = matrixValues[Matrix.MTRANS_Y]

        val contentW = d.intrinsicWidth * scale
        val contentH = d.intrinsicHeight * scale

        val deltaX = if (contentW <= vw) {
            (vw - contentW) / 2f - transX
        } else {
            val clampedX = transX.coerceIn(vw - contentW, 0f)
            clampedX - transX
        }

        val deltaY = if (contentH <= vh) {
            (vh - contentH) / 2f - transY
        } else {
            val clampedY = transY.coerceIn(vh - contentH, 0f)
            clampedY - transY
        }

        if (deltaX != 0f || deltaY != 0f) {
            drawMatrix.postTranslate(deltaX, deltaY)
        }
    }
}
