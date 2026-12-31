package com.pocopano.camera

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.tan

class PanoramaGuideView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        textAlign = Paint.Align.CENTER
        textSize = 12f * density
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
    }
    private val arcBounds = RectF()

    private var enabled = true
    private var detailed = true
    private var pose = CameraPose(0f, 0f, 0f)
    private var outsideDeg = 0f
    private var stepAngleDeg = 27f
    private var focalNormalized = CylinderGeometry.DEFAULT_FOCAL_NORMALIZED
    private var tilted = false

    fun configure(enabled: Boolean, detailed: Boolean) {
        this.enabled = enabled
        this.detailed = detailed
        invalidate()
    }

    fun update(
        pose: CameraPose,
        outsideDeg: Float,
        stepAngleDeg: Float,
        focalNormalized: Float,
        tilted: Boolean
    ) {
        this.pose = pose
        this.outsideDeg = outsideDeg
        this.stepAngleDeg = stepAngleDeg
        this.focalNormalized = focalNormalized
        this.tilted = tilted
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!enabled || width == 0 || height == 0) return

        val cx = width / 2f
        val cy = height / 2f
        val radius = 48f * density
        val fineColor = if (tilted) Color.rgb(255, 170, 64) else Color.WHITE
        val progressColor = if (abs(outsideDeg) >= stepAngleDeg) Color.rgb(105, 232, 142) else fineColor

        paint.strokeWidth = 1f * density
        paint.color = fineColor
        paint.alpha = 135
        canvas.drawLine(0f, cy, cx - radius - 12f * density, cy, paint)
        canvas.drawLine(cx + radius + 12f * density, cy, width.toFloat(), cy, paint)
        canvas.drawLine(cx, 0f, cx, cy - radius - 12f * density, paint)
        canvas.drawLine(cx, cy + radius + 12f * density, cx, height.toFloat(), paint)

        val pitchOffset = (tan(Math.toRadians(pose.pitchDeg.toDouble())).toFloat() *
            focalNormalized * width).coerceIn(-height * 0.3f, height * 0.3f)
        canvas.save()
        canvas.translate(cx, cy + pitchOffset)
        canvas.rotate(-pose.rollDeg)
        paint.strokeWidth = 1.5f * density
        paint.alpha = if (tilted) 230 else 175
        canvas.drawLine(-width.toFloat(), 0f, width.toFloat(), 0f, paint)
        canvas.restore()

        paint.color = fineColor
        paint.alpha = 225
        paint.strokeWidth = 1.5f * density
        canvas.drawCircle(cx, cy, radius, paint)
        if (detailed) {
            for (degree in 0 until 360 step 5) {
                val major = degree % 15 == 0
                val angle = Math.toRadians((degree - 90).toDouble())
                val inner = radius - (if (major) 8f else 4f) * density
                val outer = radius
                canvas.drawLine(
                    cx + kotlin.math.cos(angle).toFloat() * inner,
                    cy + kotlin.math.sin(angle).toFloat() * inner,
                    cx + kotlin.math.cos(angle).toFloat() * outer,
                    cy + kotlin.math.sin(angle).toFloat() * outer,
                    paint
                )
            }
            paint.strokeWidth = 1f * density
            paint.alpha = 80
            val gridRadius = min(width, height) * 0.28f
            canvas.drawCircle(cx, cy, gridRadius, paint)
        }

        paint.color = fineColor
        paint.alpha = 235
        paint.strokeWidth = 2f * density
        val arm = 10f * density
        canvas.drawLine(cx - arm, cy, cx + arm, cy, paint)
        canvas.drawLine(cx, cy - arm, cx, cy + arm, paint)
        paint.style = Paint.Style.FILL
        canvas.drawCircle(cx, cy, 2.5f * density, paint)
        paint.style = Paint.Style.STROKE

        arcBounds.set(cx - radius - 5f * density, cy - radius - 5f * density,
            cx + radius + 5f * density, cy + radius + 5f * density)
        paint.color = progressColor
        paint.alpha = 240
        paint.strokeWidth = 3f * density
        canvas.drawArc(arcBounds, -90f, (outsideDeg / max(stepAngleDeg, 1f) * 360f).coerceIn(-360f, 360f), false, paint)

        labelPaint.color = Color.WHITE
        labelPaint.alpha = 230
        val status = if (detailed) {
            "P ${pose.pitchDeg.roundToInt()}°  R ${pose.rollDeg.roundToInt()}°  ${abs(outsideDeg).roundToInt()}°/${stepAngleDeg.roundToInt()}°"
        } else {
            "${abs(outsideDeg).roundToInt()}° / ${stepAngleDeg.roundToInt()}°"
        }
        canvas.drawText(status, cx, cy + radius + 28f * density, labelPaint)
    }
}
