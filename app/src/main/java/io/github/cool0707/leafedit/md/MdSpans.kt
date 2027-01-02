package io.github.cool0707.leafedit.md

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.text.Layout
import android.text.Spanned
import android.text.TextPaint
import android.text.style.BackgroundColorSpan
import android.text.style.CharacterStyle
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.LineBackgroundSpan
import android.text.style.RelativeSizeSpan
import android.text.style.ReplacementSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.UpdateAppearance
import android.text.style.UpdateLayout
import kotlin.math.roundToInt

/** Marker for every span owned by the Markdown styler, so that it can find and remove its own spans. */
interface MdSpan

class MdColor(color: Int) : ForegroundColorSpan(color), MdSpan
class MdBg(color: Int) : BackgroundColorSpan(color), MdSpan
class MdStyle(style: Int) : StyleSpan(style), MdSpan
class MdSize(proportion: Float) : RelativeSizeSpan(proportion), MdSpan
class MdStrike : StrikethroughSpan(), MdSpan
class MdMono : TypefaceSpan("monospace"), MdSpan

/**
 * A span whose accent-coloured part is not drawn with the text but on top of it, every time the
 * view is drawn: its colour depends on where it currently is on screen, while the text itself is
 * drawn once and then only moved when the document scrolls.
 */
interface MdOverlay {
    /**
     * Draws the part of the span that lies in [start, end) of [text], in the coordinates of
     * [layout]. [work] is a scratch paint.
     */
    fun drawOverlay(canvas: Canvas, layout: Layout, text: Spanned, start: Int, end: Int, host: MdStyler.Host, work: TextPaint)
}

/** Accent-coloured text (list numbers, tags, ...): invisible in the text pass, drawn as an overlay. */
class MdAccent : CharacterStyle(), UpdateAppearance, MdSpan, MdOverlay {
    override fun updateDrawState(tp: TextPaint) {
        tp.color = 0
    }

    override fun drawOverlay(canvas: Canvas, layout: Layout, text: Spanned, start: Int, end: Int, host: MdStyler.Host, work: TextPaint) {
        var line = layout.getLineForOffset(start)
        var s = start
        while (s < end) {
            val e = minOf(end, layout.getLineEnd(line))
            if (e > s) {
                // The text as the layout draws it there (size, weight, strike-through), in our colour.
                work.set(layout.paint)
                var replaced = false
                for (cs in text.getSpans(s, s + 1, CharacterStyle::class.java)) {
                    if (cs is MdAccent || text.getSpanStart(cs) > s || text.getSpanEnd(cs) <= s) continue
                    // Something else is shown in place of this text.
                    if (cs is ReplacementSpan) replaced = true
                    cs.updateDrawState(work)
                }
                if (!replaced) {
                    work.color = host.accentInkAt((layout.getLineTop(line) + layout.getLineBottom(line)) / 2)
                    canvas.drawText(text, s, e, layout.getPrimaryHorizontal(s), layout.getLineBaseline(line).toFloat(), work)
                }
            }
            line++
            if (line >= layout.lineCount) break
            s = maxOf(e, layout.getLineStart(line))
        }
    }
}

/** Not drawn: carries the destination of a link for tap handling. */
class MdLink(@JvmField val url: String) : MdSpan

/** Not drawn: marks a line whose Markdown syntax is currently shown (the line the cursor is on). */
class MdReveal(
    /**
     * The line has to show its Markdown source even when it is a table row (a search match in it
     * would otherwise be invisible). A row the cursor is on stays rendered: its cells are edited
     * one at a time.
     */
    @JvmField val source: Boolean = false,
) : MdSpan

/** Collapses syntax markers to nothing while keeping them in the text. */
class MdHidden : ReplacementSpan(), MdSpan {
    override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
        if (fm != null) paint.getFontMetricsInt(fm)
        return 0
    }

    override fun draw(
        canvas: Canvas, text: CharSequence?, start: Int, end: Int,
        x: Float, top: Int, y: Int, bottom: Int, paint: Paint,
    ) = Unit
}

/** Draws a round bullet in place of the "-", "*" or "+" list marker (same advance, so nothing shifts). */
class MdBullet : ReplacementSpan(), MdSpan, MdOverlay {
    override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
        if (fm != null) paint.getFontMetricsInt(fm)
        return paint.measureText(text, start, end).roundToInt()
    }

    override fun draw(
        canvas: Canvas, text: CharSequence, start: Int, end: Int,
        x: Float, top: Int, y: Int, bottom: Int, paint: Paint,
    ) = Unit

    override fun drawOverlay(canvas: Canvas, layout: Layout, text: Spanned, start: Int, end: Int, host: MdStyler.Host, work: TextPaint) {
        val a = text.getSpanStart(this)
        if (a < start) return
        val line = layout.getLineForOffset(a)
        work.set(layout.paint)
        val w = work.measureText(text, a, text.getSpanEnd(this))
        val y = layout.getLineBaseline(line) + (work.ascent() + work.descent()) / 2f
        work.color = host.accentInkAt(y.roundToInt())
        work.style = Paint.Style.FILL
        canvas.drawCircle(layout.getPrimaryHorizontal(a) + w / 2f, y, work.textSize * 0.12f, work)
    }
}

/** Draws a task checkbox in place of "[ ]" / "[x]". */
class MdCheckbox(
    @JvmField val checked: Boolean,
    private val border: Int,
    private val check: Int,
) : ReplacementSpan(), MdSpan, MdOverlay {
    private val rect = RectF()
    private val path = Path()

    override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
        if (fm != null) paint.getFontMetricsInt(fm)
        return widthFor(paint.textSize)
    }

    override fun draw(
        canvas: Canvas, text: CharSequence?, start: Int, end: Int,
        x: Float, top: Int, y: Int, bottom: Int, paint: Paint,
    ) {
        // A checked box is filled with the accent colour: that is the overlay's job.
        if (!checked) drawBox(canvas, x, y, paint, 0)
    }

    override fun drawOverlay(canvas: Canvas, layout: Layout, text: Spanned, start: Int, end: Int, host: MdStyler.Host, work: TextPaint) {
        val a = text.getSpanStart(this)
        if (!checked || a < start) return
        val line = layout.getLineForOffset(a)
        work.set(layout.paint)
        val y = layout.getLineBaseline(line)
        val fill = host.accentFillAt((y + (work.ascent() + work.descent()) / 2f).roundToInt())
        drawBox(canvas, layout.getPrimaryHorizontal(a), y, work, fill)
    }

    private fun drawBox(canvas: Canvas, x: Float, y: Int, paint: Paint, fillColor: Int) {
        val size = paint.textSize * 0.84f
        val cy = y + (paint.ascent() + paint.descent()) / 2f
        val left = x + paint.textSize * 0.04f
        rect.set(left, cy - size / 2f, left + size, cy + size / 2f)
        val r = size * 0.18f
        val oldColor = paint.color
        val oldStyle = paint.style
        val oldWidth = paint.strokeWidth
        val oldCap = paint.strokeCap
        val stroke = size * 0.1f
        if (checked) {
            paint.style = Paint.Style.FILL
            paint.color = fillColor
            canvas.drawRoundRect(rect, r, r, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = stroke * 1.2f
            paint.strokeCap = Paint.Cap.ROUND
            paint.color = check
            path.rewind()
            path.moveTo(rect.left + size * 0.24f, rect.top + size * 0.52f)
            path.lineTo(rect.left + size * 0.43f, rect.top + size * 0.70f)
            path.lineTo(rect.left + size * 0.77f, rect.top + size * 0.31f)
            canvas.drawPath(path, paint)
        } else {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = stroke
            paint.color = border
            rect.inset(stroke / 2f, stroke / 2f)
            canvas.drawRoundRect(rect, r, r, paint)
        }
        paint.color = oldColor
        paint.style = oldStyle
        paint.strokeWidth = oldWidth
        paint.strokeCap = oldCap
    }

    companion object {
        fun widthFor(textSize: Float): Int = (textSize * 1.0f).roundToInt()
    }
}

/** Draws a horizontal rule in place of "---". */
class MdHr(private val color: Int, private val thickness: Float) : ReplacementSpan(), MdSpan {
    override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
        if (fm != null) paint.getFontMetricsInt(fm)
        return paint.measureText(text, start, end).roundToInt()
    }

    override fun draw(
        canvas: Canvas, text: CharSequence, start: Int, end: Int,
        x: Float, top: Int, y: Int, bottom: Int, paint: Paint,
    ) {
        val oldColor = paint.color
        val oldStyle = paint.style
        paint.color = color
        paint.style = Paint.Style.FILL
        val cy = (top + bottom) / 2f
        // The rule spans the whole line; drawing is clipped to the text area by the view.
        canvas.drawRect(x, cy - thickness / 2f, x + 100000f, cy + thickness / 2f, paint)
        paint.color = oldColor
        paint.style = oldStyle
    }
}

/**
 * Background of a line inside a fenced code block / front matter. Also records the block state
 * before and after the line, which is what incremental re-styling resumes from.
 */
class MdCodeLine(
    @JvmField val before: LineState,
    @JvmField val after: LineState,
    private val color: Int,
) : LineBackgroundSpan, MdSpan {
    override fun drawBackground(
        canvas: Canvas, paint: Paint, left: Int, right: Int, top: Int, baseline: Int, bottom: Int,
        text: CharSequence, start: Int, end: Int, lineNumber: Int,
    ) {
        val oldColor = paint.color
        val oldStyle = paint.style
        paint.color = color
        paint.style = Paint.Style.FILL
        canvas.drawRect(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat(), paint)
        paint.color = oldColor
        paint.style = oldStyle
    }
}

/** Block quote: indents the line and draws one bar per nesting level. */
class MdQuote(
    private val depth: Int,
    private val indent: Int,
    private val barWidth: Int,
    private val color: Int,
) : LeadingMarginSpan, UpdateLayout, MdSpan {
    override fun getLeadingMargin(first: Boolean): Int = depth * indent

    override fun drawLeadingMargin(
        c: Canvas, p: Paint, x: Int, dir: Int, top: Int, baseline: Int, bottom: Int,
        text: CharSequence?, start: Int, end: Int, first: Boolean, layout: Layout?,
    ) {
        val oldColor = p.color
        val oldStyle = p.style
        p.color = color
        p.style = Paint.Style.FILL
        for (i in 0 until depth) {
            val a = (x + dir * i * indent).toFloat()
            val b = a + dir * barWidth
            c.drawRect(minOf(a, b), top.toFloat(), maxOf(a, b), bottom.toFloat(), p)
        }
        p.color = oldColor
        p.style = oldStyle
    }
}

/** Hanging indent: wrapped lines of a list item align with the item text. */
class MdHang(private val rest: Int) : LeadingMarginSpan, UpdateLayout, MdSpan {
    override fun getLeadingMargin(first: Boolean): Int = if (first) 0 else rest

    override fun drawLeadingMargin(
        c: Canvas?, p: Paint?, x: Int, dir: Int, top: Int, baseline: Int, bottom: Int,
        text: CharSequence?, start: Int, end: Int, first: Boolean, layout: Layout?,
    ) = Unit
}
