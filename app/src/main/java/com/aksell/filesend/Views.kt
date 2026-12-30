package com.aksell.filesend

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.view.View

/** Color palette respecting system night mode. */
class Palette(context: Context) {
    val night: Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    val bg = if (night) Color.parseColor("#121218") else Color.parseColor("#F4F5FB")
    val surface = if (night) Color.parseColor("#1E1E28") else Color.WHITE
    val surfaceMuted = if (night) Color.parseColor("#262633") else Color.parseColor("#EEF0F7")
    val text = if (night) Color.parseColor("#F3F4F6") else Color.parseColor("#1B1B25")
    val muted = if (night) Color.parseColor("#9CA3AF") else Color.parseColor("#6B7280")
    val border = if (night) Color.parseColor("#343442") else Color.parseColor("#E2E4EF")
    val accent = Color.parseColor("#6D4BD8")
    val green = Color.parseColor("#16A34A")
    val greenBright = Color.parseColor("#22C55E")
    val orange = Color.parseColor("#D97706")
    val red = Color.parseColor("#DC2626")
}

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

fun rounded(color: Int, radiusDp: Float, ctx: Context): GradientDrawable =
    GradientDrawable().apply {
        setColor(color)
        cornerRadius = radiusDp * ctx.resources.displayMetrics.density
    }

fun roundedStroke(fill: Int, stroke: Int, radiusDp: Float, ctx: Context, dash: Boolean = false): GradientDrawable =
    GradientDrawable().apply {
        setColor(fill)
        cornerRadius = radiusDp * ctx.resources.displayMetrics.density
        val d = ctx.resources.displayMetrics.density
        if (dash) setStroke((2 * d).toInt(), stroke, 8 * d, 6 * d)
        else setStroke((1 * d).toInt(), stroke)
    }

fun oval(color: Int): GradientDrawable =
    GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

/**
 * Animated dashed connector bar of the 3-step stepper.
 * Inactive: translucent white dashes flowing. Active/done: green with glow.
 */
class StepBarView(context: Context) : View(context) {
    var green: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private var phase = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        style = Paint.Style.STROKE
    }
    private var animating = false

    private val ticker = object : Runnable {
        override fun run() {
            if (!animating) return
            phase = (phase + 2.2f) % 28f
            invalidate()
            postDelayed(this, 40)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        animating = true
        post(ticker)
    }

    override fun onDetachedFromWindow() {
        animating = false
        removeCallbacks(ticker)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val d = resources.displayMetrics.density
        paint.strokeWidth = 5 * d
        paint.pathEffect = DashPathEffect(floatArrayOf(10 * d, 8 * d), -phase * d / 2f)
        if (green) {
            paint.color = Color.parseColor("#22C55E")
            paint.setShadowLayer(6 * d, 0f, 0f, Color.argb(160, 34, 197, 94))
        } else {
            paint.color = Color.argb(150, 255, 255, 255)
            paint.clearShadowLayer()
        }
        val y = height / 2f
        canvas.drawLine(2 * d, y, width - 2 * d, y, paint)
    }
}
