package io.github.cool0707.leafedit

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.View
import kotlin.math.roundToInt

/**
 * Background filled with the accent gradient as it runs down the whole window (yellow-green at
 * the top, green at the bottom): the view shows the part of the gradient that it covers, so its
 * colour follows from where it is on screen, like the accents in the text.
 */
class AccentDrawable(private val start: Int, private val end: Int) : Drawable() {
    private val paint = Paint()
    private val location = IntArray(2)
    private var shaderTop = 0
    private var shaderBottom = 0
    private var shaderFrom = 0
    private var shaderTo = 0

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        val view = callback as? View
        var from = start
        var to = end
        if (view != null) {
            view.getLocationInWindow(location)
            val h = view.rootView.height.coerceAtLeast(1).toFloat()
            from = mix(start, end, (location[1] + b.top) / h)
            to = mix(start, end, (location[1] + b.bottom) / h)
        }
        if (paint.shader == null || shaderTop != b.top || shaderBottom != b.bottom || shaderFrom != from || shaderTo != to) {
            shaderTop = b.top
            shaderBottom = b.bottom
            shaderFrom = from
            shaderTo = to
            paint.shader = LinearGradient(0f, b.top.toFloat(), 0f, b.bottom.toFloat(), from, to, Shader.TileMode.CLAMP)
        }
        canvas.drawRect(b, paint)
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.OPAQUE

    companion object {
        /** The colour at the fraction [f] (0 = top of the window, 1 = bottom) between [start] and [end]. */
        fun mix(start: Int, end: Int, f: Float): Int {
            val t = f.coerceIn(0f, 1f)
            return Color.argb(
                255,
                (Color.red(start) + (Color.red(end) - Color.red(start)) * t).roundToInt(),
                (Color.green(start) + (Color.green(end) - Color.green(start)) * t).roundToInt(),
                (Color.blue(start) + (Color.blue(end) - Color.blue(start)) * t).roundToInt(),
            )
        }
    }
}
