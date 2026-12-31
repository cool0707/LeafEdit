package io.github.cool0707.leafedit.md

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.text.Spanned
import android.text.TextPaint
import android.text.TextUtils
import android.text.style.LineBackgroundSpan
import android.text.style.LineHeightSpan
import android.text.style.UpdateLayout
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * One picture referenced by the document. Shared by every embed of the same source; filled in
 * asynchronously by the image loader (always on the UI thread).
 */
class MdImage(@JvmField val spec: String) {
    @JvmField var state = LOADING
    /** Size in pixels of the picture itself; 0 until it is known. */
    @JvmField var w = 0
    @JvmField var h = 0
    /** Decoded on demand when the picture is drawn; dropped again under memory pressure. */
    @JvmField var bitmap: Bitmap? = null
    /** Bumped whenever [state] or the size changes: embeds lay themselves out again. */
    @JvmField var rev = 0
    /** Owned by the loader: where the bytes come from once resolved, and decode bookkeeping. */
    @JvmField var source: Any? = null
    @JvmField var decoding = false
    @JvmField var wanted = 0

    companion object {
        const val LOADING = 0
        const val READY = 1
        /** A relative path, and no folder the app may read contains the document. */
        const val NO_ACCESS = 2
        const val NOT_FOUND = 3
        /** A picture on the web while loading those is switched off. */
        const val REMOTE_OFF = 4
        /** A relative path in a document that has not been saved anywhere yet. */
        const val UNSAVED = 5
        const val FAILED = 6
    }
}

/**
 * Shows the pictures embedded in one text line. The embed syntax itself stays ordinary (hidden or
 * visible) text; this span adds room for the pictures to the line and draws them there:
 * - [collapsed]: the line shows nothing else, so the pictures take the place of the text line;
 * - otherwise they go below the line's text (also while the line is being edited, so that a
 *   picture does not vanish when the cursor enters its line).
 */
class MdImageLine(
    private val host: MdStyler.Host,
    private val images: Array<MdImage>,
    /** Requested display width per picture in dp, 0 = natural size. */
    private val widths: IntArray,
    private val labels: Array<String>,
    @JvmField val collapsed: Boolean,
    private val indent: Int,
    private val colors: MdStyler.Colors,
) : LineHeightSpan, LineBackgroundSpan, UpdateLayout, MdSpan {

    private var stamp = -1
    private var forWidth = -1
    private var forTextSize = 0f
    private var height = 0
    /** left, top, width, height per picture, relative to the top left of the picture area. */
    private val boxes = FloatArray(images.size * 4)
    private var texts: Array<CharSequence?>? = null
    private var chipPaint: TextPaint? = null
    private val rect = RectF()

    private fun currentStamp(): Int {
        var s = 0
        for (im in images) s = s * 31 + im.rev
        return s
    }

    /** True when a picture changed since this span was last laid out. */
    fun stale(): Boolean = stamp != currentStamp()

    fun contains(image: MdImage): Boolean = images.any { it === image }

    private fun ensure() {
        val base = host.measurePaint()
        val avail = host.tableWidthPx().let { if (it > 0) (it - indent).coerceAtLeast(1) else 0 }
        val st = currentStamp()
        if (st == stamp && avail == forWidth && base.textSize == forTextSize) return
        stamp = st
        forWidth = avail
        forTextSize = base.textSize
        val p = chipPaint ?: TextPaint(Paint.ANTI_ALIAS_FLAG).also { chipPaint = it }
        p.typeface = base.typeface
        p.textSize = base.textSize * 0.85f
        val density = host.densityPx(1f)
        val gap = base.textSize * 0.35f
        val chipPad = base.textSize * 0.6f
        val chipH = ceil(p.descent() - p.ascent() + base.textSize * 0.5f)
        val t = arrayOfNulls<CharSequence>(images.size)
        var x = 0f
        var y = gap
        var rowH = 0f
        for (i in images.indices) {
            val im = images[i]
            var bw: Float
            var bh: Float
            if (im.state == MdImage.READY && im.w > 0 && im.h > 0) {
                bw = (if (widths[i] > 0) widths[i] else im.w) * density
                if (avail > 0) bw = min(bw, avail.toFloat())
                bw = max(bw, 1f)
                bh = max(1f, (bw * im.h / im.w).roundToInt().toFloat())
            } else {
                val status = host.imageStatus(im.state)
                val full = if (labels[i].isEmpty()) status else labels[i] + "  –  " + status
                val room = if (avail > 0) avail - 2 * chipPad else Float.MAX_VALUE
                val shown = if (p.measureText(full) <= room) full else TextUtils.ellipsize(full, p, max(room, 1f), TextUtils.TruncateAt.MIDDLE)
                t[i] = shown
                bw = p.measureText(shown, 0, shown.length) + 2 * chipPad
                bh = chipH
            }
            if (x > 0f && avail > 0 && x + bw > avail) {
                x = 0f
                y += rowH + gap
                rowH = 0f
            }
            boxes[4 * i] = x
            boxes[4 * i + 1] = y
            boxes[4 * i + 2] = bw
            boxes[4 * i + 3] = bh
            x += bw + gap
            rowH = max(rowH, bh)
        }
        texts = t
        height = ceil(y + rowH + gap).toInt()
    }

    private fun isLastLine(text: CharSequence, end: Int): Boolean =
        text !is Spanned || end >= text.getSpanEnd(this)

    override fun chooseHeight(
        text: CharSequence, start: Int, end: Int, spanstartv: Int, lineHeight: Int, fm: Paint.FontMetricsInt,
    ) {
        if (!isLastLine(text, end)) return
        ensure()
        // The layout multiplies every line's height by the line spacing, except for the very last
        // line of the text.
        val lastOfText = end >= text.length && (end == 0 || text[end - 1] != '\n')
        val mult = host.lineSpacingMultiplier()
        val extra = if (lastOfText || mult <= 0f) height else ceil(height / mult).toInt()
        if (collapsed) {
            fm.ascent = -extra
            fm.top = -extra
            fm.descent = 0
            fm.bottom = 0
        } else {
            fm.descent += extra
            fm.bottom = max(fm.bottom, fm.descent)
        }
    }

    override fun drawBackground(
        canvas: Canvas, paint: Paint, left: Int, right: Int, top: Int, baseline: Int, bottom: Int,
        text: CharSequence, start: Int, end: Int, lineNumber: Int,
    ) {
        if (!isLastLine(text, end)) return
        ensure()
        val ox = left + indent.toFloat()
        val oy = areaTop(top, bottom).toFloat()
        val oldColor = paint.color
        val oldStyle = paint.style
        val oldWidth = paint.strokeWidth
        val p = chipPaint
        val t = texts
        for (i in images.indices) {
            val im = images[i]
            rect.set(ox + boxes[4 * i], oy + boxes[4 * i + 1], ox + boxes[4 * i] + boxes[4 * i + 2], oy + boxes[4 * i + 1] + boxes[4 * i + 3])
            val label = t?.get(i)
            if (label != null && p != null) {
                val r = rect.height() / 4f
                paint.style = Paint.Style.FILL
                paint.color = colors.codeBg
                canvas.drawRoundRect(rect, r, r, paint)
                p.color = colors.secondary
                canvas.drawText(label, 0, label.length, rect.left + (rect.width() - p.measureText(label, 0, label.length)) / 2f,
                    rect.centerY() - (p.ascent() + p.descent()) / 2f, p)
                continue
            }
            val want = rect.width().roundToInt()
            val bmp = im.bitmap
            if (bmp == null || bmp.isRecycled) {
                paint.style = Paint.Style.FILL
                paint.color = colors.codeBg
                canvas.drawRect(rect, paint)
                host.requestBitmap(im, want)
            } else {
                canvas.drawBitmap(bmp, null, rect, BITMAP_PAINT)
                // Decoded for a narrower window (e.g. before unfolding): get a sharper copy.
                if (bmp.width * 3 < want * 2 && bmp.width < im.w) host.requestBitmap(im, want)
            }
        }
        paint.color = oldColor
        paint.style = oldStyle
        paint.strokeWidth = oldWidth
    }

    private fun areaTop(lineTop: Int, lineBottom: Int): Int = if (collapsed) lineTop else lineBottom - height

    /**
     * The picture at ([x], [y]), given in the coordinates of the text layout, for the layout line
     * from [lineTop] to [lineBottom] (the last one of this span's text line).
     */
    fun imageAt(x: Float, y: Float, lineTop: Int, lineBottom: Int): MdImage? {
        ensure()
        val rx = x - indent
        val ry = y - areaTop(lineTop, lineBottom)
        for (i in images.indices) {
            if (rx >= boxes[4 * i] && rx < boxes[4 * i] + boxes[4 * i + 2] &&
                ry >= boxes[4 * i + 1] && ry < boxes[4 * i + 1] + boxes[4 * i + 3]
            ) return images[i]
        }
        return null
    }

    /** Height in pixels of the picture area (for tests). */
    fun areaHeight(): Int {
        ensure()
        return height
    }

    private companion object {
        val BITMAP_PAINT = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    }
}
