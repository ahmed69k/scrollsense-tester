package com.example.scrollsensetester

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import kotlin.math.cos
import kotlin.math.sin

/**
 * One 1–9 Self-Assessment Manikin (SAM) row, drawn like the paper version: a manikin at 1, 3, 5, 7, 9 and
 * a box with a dot at the in-between values. The participant taps a value; [onChange] gets 1..9.
 *
 *  - [Kind.VALENCE]: smiling (1) → neutral (5) → frowning (9).
 *  - [Kind.AROUSAL]: "exploding" body, shaking (1) → still, eyes closed (9).
 *
 * The values are stored exactly as shown (1 = left end), so for valence 1 = most pleasant and for arousal
 * 1 = most excited.
 */
@SuppressLint("ViewConstructor")
class SamScaleView(
    context: Context,
    private val kind: Kind,
    private val onChange: (Int) -> Unit,
) : View(context) {

    enum class Kind { VALENCE, AROUSAL }

    /** 0 = nothing chosen yet. */
    var value = 0
        private set

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    private fun sp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

    private val ink = Color.parseColor("#E6EEFF")
    private val inkOnSelected = Color.parseColor("#11151F")
    private val accent = Color.parseColor("#60A5FA")
    private val muted = Color.parseColor("#9EA8C2")

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val number = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = sp(12f)
        typeface = Typeface.DEFAULT_BOLD
    }
    private val path = Path()
    private val rect = RectF()

    private val numberArea get() = dp(20f)

    init {
        isClickable = true
        contentDescription = if (kind == Kind.VALENCE) "Pleasure scale, 1 to 9" else "Arousal scale, 1 to 9"
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val unit = w / 9f / 24f                   // each figure is designed on a 24 × 32 grid
        setMeasuredDimension(w, (unit * 32f + dp(6f) + numberArea).toInt())
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.action == MotionEvent.ACTION_UP) {
            val v = (e.x / (width / 9f)).toInt().coerceIn(0, 8) + 1
            if (v != value) {
                value = v
                invalidate()
                onChange(v)
            }
            performClick()
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    override fun onDraw(canvas: Canvas) {
        val cw = width / 9f
        val u = cw / 24f
        stroke.strokeWidth = (u * 1.3f).coerceAtLeast(dp(1f))
        for (i in 0 until 9) {
            val v = i + 1
            val x0 = i * cw
            val selected = v == value
            if (selected) {
                fill.color = accent
                rect.set(x0 + dp(1f), 0f, x0 + cw - dp(1f), height.toFloat())
                canvas.drawRoundRect(rect, dp(8f), dp(8f), fill)
            }
            val c = if (selected) inkOnSelected else ink
            canvas.save()
            canvas.translate(x0, dp(3f))
            if (v % 2 == 1) drawManikin(canvas, u, v, c) else drawBox(canvas, u, c)
            canvas.restore()

            number.color = if (selected) inkOnSelected else muted
            canvas.drawText(v.toString(), x0 + cw / 2f, height - dp(6f), number)
        }
    }

    /** The in-between values: a plain box with the body dot. */
    private fun drawBox(canvas: Canvas, u: Float, color: Int) {
        stroke.color = color
        fill.color = color
        canvas.drawRect(4 * u, 11 * u, 20 * u, 27 * u, stroke)
        canvas.drawCircle(12 * u, 19 * u, 2.2f * u, fill)
    }

    private fun drawManikin(canvas: Canvas, u: Float, v: Int, color: Int) {
        stroke.color = color
        fill.color = color
        val t = (v - 1) / 8f                     // 0 at the left end, 1 at the right end

        // Head with the "hair" band, body, arms, legs, body dot.
        canvas.drawRect(7 * u, 1 * u, 17 * u, 10 * u, stroke)
        canvas.drawLine(7 * u, 3 * u, 17 * u, 3 * u, stroke)
        canvas.drawRect(5 * u, 11 * u, 19 * u, 25 * u, stroke)
        canvas.drawRect(2 * u, 13 * u, 5 * u, 18 * u, stroke)
        canvas.drawRect(19 * u, 13 * u, 22 * u, 18 * u, stroke)
        canvas.drawRect(7 * u, 25 * u, 11 * u, 30 * u, stroke)
        canvas.drawRect(13 * u, 25 * u, 17 * u, 30 * u, stroke)
        canvas.drawCircle(12 * u, 18 * u, 2.2f * u, fill)

        when (kind) {
            Kind.VALENCE -> {
                eyes(canvas, u, closed = false)
                // Mouth: smile at 1, flat at 5, frown at 9.
                val bend = 2.4f * (1f - 2f * t)
                mouth(canvas, u, bend)
            }
            Kind.AROUSAL -> {
                eyes(canvas, u, closed = v == 9)
                mouth(canvas, u, if (v <= 3) 1.2f else 0.6f)
                // Burst in the body: big at 1, gone at 9.
                val burst = when (v) { 1 -> 8.5f; 3 -> 6f; 5 -> 4f; 7 -> 2.8f; else -> 0f }
                if (burst > 0f) star(canvas, u, 12f, 18f, burst)
                if (v == 1) shake(canvas, u)
            }
        }
    }

    private fun eyes(canvas: Canvas, u: Float, closed: Boolean) {
        if (closed) {
            canvas.drawLine(9 * u, 5.3f * u, 11 * u, 5.3f * u, stroke)
            canvas.drawLine(13 * u, 5.3f * u, 15 * u, 5.3f * u, stroke)
        } else {
            canvas.drawCircle(10 * u, 5.3f * u, 0.8f * u, fill)
            canvas.drawCircle(14 * u, 5.3f * u, 0.8f * u, fill)
        }
    }

    /** [bend] > 0 = smile, < 0 = frown. */
    private fun mouth(canvas: Canvas, u: Float, bend: Float) {
        path.reset()
        val y = 7.8f * u - bend * u / 2f
        path.moveTo(9.5f * u, y)
        path.quadTo(12 * u, y + bend * u, 14.5f * u, y)
        canvas.drawPath(path, stroke)
    }

    private fun star(canvas: Canvas, u: Float, cx: Float, cy: Float, r: Float) {
        path.reset()
        val points = 9
        for (k in 0 until points * 2) {
            val rad = if (k % 2 == 0) r else r * 0.45f
            val a = Math.PI * k / points - Math.PI / 2
            val px = (cx + rad * cos(a)).toFloat() * u
            val py = (cy + rad * sin(a)).toFloat() * u
            if (k == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        path.close()
        canvas.drawPath(path, stroke)
    }

    /** Little motion lines around the head and arms (the "shaking" figure at 1). */
    private fun shake(canvas: Canvas, u: Float) {
        canvas.drawLine(5 * u, 1 * u, 4 * u, 4 * u, stroke)
        canvas.drawLine(19 * u, 1 * u, 20 * u, 4 * u, stroke)
        canvas.drawLine(0.6f * u, 12 * u, 0.6f * u, 15 * u, stroke)
        canvas.drawLine(23.4f * u, 12 * u, 23.4f * u, 15 * u, stroke)
    }
}
