package io.github.cool0707.leafedit.md

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.LineBackgroundSpan
import android.text.style.LineHeightSpan
import android.text.style.ReplacementSpan
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Geometry of one rendered table: column widths and one text layout per cell. Shared by the
 * [MdTableRow] spans of the table's lines. Laid out lazily for the width the editor reports, so a
 * table re-wraps by itself when the window is resized or the device is unfolded.
 */
class MdTable(
    private val host: MdStyler.Host,
    /** Styled cell texts, [row][column]; row 0 is the header. */
    private val cells: Array<Array<CharSequence>>,
    /** Per column: 0 = default, 1 = left, 2 = center, 3 = right. */
    private val aligns: IntArray,
    private val ruleColor: Int,
    private val headerColor: Int,
    /** The cell that is being edited in place, or -1: its text is left to the editor on top of it. */
    private val editRow: Int = -1,
    private val editCol: Int = -1,
    private val editColor: Int = 0,
) {
    private val paint = TextPaint(host.measurePaint()).also { it.color = host.textColor() }
    private val fill = Paint().also { it.style = Paint.Style.FILL }
    private val cols = aligns.size
    private val em = paint.textSize
    private val padH = (em * 0.55f).roundToInt()
    private val padV = (em * 0.32f).roundToInt()
    private val border = host.densityPx(1f).roundToInt().coerceAtLeast(1)
    private val ruleHeight = host.densityPx(1.5f).roundToInt().coerceAtLeast(2)

    private var laidOutFor = Int.MIN_VALUE
    /** x of the left edge of each vertical border; the last entry is the right border. */
    private val edges = IntArray(cols + 1)
    private val layouts = arrayOfNulls<StaticLayout>(cells.size * cols)
    private val heights = IntArray(cells.size)
    private val colWidths = IntArray(cols)

    val columns: Int get() = cols
    /** Line spacing inside a cell: tighter than in running text. */
    val cellSpacing: Float = 1f + (host.lineSpacingMultiplier() - 1f) * 0.6f

    /** 0 = default, 1 = left, 2 = center, 3 = right. */
    fun alignOf(col: Int): Int = if (col in 0 until cols) aligns[col] else 0

    /** The text area of a cell, relative to the top left corner of its row. */
    fun cellBounds(row: Int, col: Int, out: Rect) {
        ensure()
        val c = col.coerceIn(0, cols - 1)
        val left = edges[c] + border + padH
        out.set(left, padV, left + colWidths[c], heights[row.coerceIn(0, heights.size - 1)] - padV)
    }

    var width = 0
        private set

    @SuppressLint("WrongConstant") // the break strategy constant of LineBreaker has the same value but needs API 29
    private fun ensure() {
        val avail = host.tableWidthPx()
        if (avail == laidOutFor) return
        laidOutFor = avail
        val n = cols
        val minW = ceil(em * 1.5f).toInt()
        val w = IntArray(n)
        var total = 0
        for (c in 0 until n) {
            var m = minW
            for (r in cells.indices) m = maxOf(m, ceil(Layout.getDesiredWidth(cells[r][c], paint)).toInt())
            w[c] = m
            total += m
        }
        val overhead = n * 2 * padH + (n + 1) * border
        if (avail > 0 && total + overhead > avail) {
            // Too wide: narrow columns keep their natural width, the others share what is left
            // and wrap their text.
            var room = maxOf(avail - overhead, n * em.toInt())
            var left = n
            val done = BooleanArray(n)
            while (left > 0) {
                val share = room / left
                var changed = false
                for (c in 0 until n) {
                    if (!done[c] && w[c] <= share) {
                        done[c] = true
                        room -= w[c]
                        left--
                        changed = true
                    }
                }
                if (!changed) {
                    for (c in 0 until n) if (!done[c]) w[c] = share.coerceAtLeast(1)
                    break
                }
            }
        }
        var x = 0
        for (c in 0 until n) {
            colWidths[c] = w[c]
            edges[c] = x
            x += border + padH + w[c] + padH
        }
        edges[n] = x
        width = x + border
        val spacing = cellSpacing
        for (r in cells.indices) {
            var h = 0
            for (c in 0 until n) {
                val cs = cells[r][c]
                val l = StaticLayout.Builder.obtain(cs, 0, cs.length, paint, w[c])
                    .setAlignment(
                        when (aligns[c]) {
                            2 -> Layout.Alignment.ALIGN_CENTER
                            3 -> Layout.Alignment.ALIGN_OPPOSITE
                            else -> Layout.Alignment.ALIGN_NORMAL
                        },
                    )
                    .setLineSpacing(0f, spacing)
                    .setIncludePad(false)
                    // The same line breaking as the text field a cell is edited in.
                    .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
                    .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                    .build()
                layouts[r * n + c] = l
                h = maxOf(h, l.height)
            }
            heights[r] = h + 2 * padV
        }
    }

    /** Height of [row]; -1 is the rule drawn in place of the delimiter row. */
    fun rowHeight(row: Int): Int {
        ensure()
        return if (row < 0) ruleHeight else heights[row]
    }

    fun measuredWidth(): Int {
        ensure()
        return width
    }

    /** Index of the column at [x] (relative to the table's left edge). */
    fun columnAt(x: Float): Int {
        ensure()
        for (c in 0 until cols) if (x < edges[c + 1]) return c
        return cols - 1
    }

    fun drawBackground(canvas: Canvas, row: Int, left: Int, top: Int, bottom: Int) {
        if (row != 0) return
        ensure()
        fill.color = headerColor
        canvas.drawRect(left.toFloat(), top.toFloat(), (left + width).toFloat(), bottom.toFloat(), fill)
    }

    fun draw(canvas: Canvas, row: Int, x: Float, top: Int, bottom: Int, drawTop: Boolean) {
        ensure()
        val t = top.toFloat()
        fill.color = ruleColor
        if (row < 0) {
            canvas.drawRect(x, t, x + width, bottom.toFloat(), fill)
            return
        }
        val h = heights[row]
        // The last line of a document gets no line spacing and can end up shorter than the row.
        val b = maxOf(bottom, top + h).toFloat()
        for (c in 0..cols) canvas.drawRect(x + edges[c], t, x + edges[c] + border, b, fill)
        canvas.drawRect(x, b - border, x + width, b, fill)
        if (drawTop) canvas.drawRect(x, t, x + width, t + border, fill)
        val dy = t + padV + ((b - t - h) / 2f).coerceAtLeast(0f)
        if (row == editRow && editCol in 0 until cols) {
            // Frame the cell that is being edited.
            val s = (border * 2).toFloat()
            val l = x + edges[editCol]
            val r = x + edges[editCol + 1] + border
            fill.color = editColor
            canvas.drawRect(l, t, r, t + s, fill)
            canvas.drawRect(l, b - s, r, b, fill)
            canvas.drawRect(l, t, l + s, b, fill)
            canvas.drawRect(r - s, t, r, b, fill)
        }
        for (c in 0 until cols) {
            if (row == editRow && c == editCol) continue
            val l = layouts[row * cols + c] ?: continue
            canvas.save()
            canvas.translate(x + edges[c] + border + padH, dy)
            l.draw(canvas)
            canvas.restore()
        }
    }
}

/** Not drawn: marks a line that is a table row; [delimiter] is the "|---|---|" row. */
class MdTableLine(@JvmField val delimiter: Boolean) : MdSpan

/**
 * Replaces the source text of one table line by the rendered row (or, for [row] == -1, by the
 * rule under the header). The line's height comes from the row, so cells can wrap.
 */
class MdTableRow(
    @JvmField val table: MdTable,
    @JvmField val row: Int,
    /** Draw the top border too: the line above is not a rendered row of this table. */
    @JvmField val drawTop: Boolean,
    /** Per cell, the offset (relative to the line start) where its content ends. */
    private val cellEnds: IntArray,
    private val lineSpacing: Float,
) : ReplacementSpan(), LineBackgroundSpan, LineHeightSpan, MdSpan {

    override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
        val w = table.measuredWidth()
        if (fm != null) setHeight(fm)
        return w
    }

    /**
     * The line is exactly as high as the row. A replacement span alone cannot guarantee that: the
     * layout also takes the line break's metrics and a minimum line height into account.
     */
    override fun chooseHeight(
        text: CharSequence?, start: Int, end: Int, spanstartv: Int, lineHeight: Int, fm: Paint.FontMetricsInt,
    ) = setHeight(fm)

    private fun setHeight(fm: Paint.FontMetricsInt) {
        // The layout multiplies the line height by the line spacing; cancel that out.
        val h = (table.rowHeight(row) / lineSpacing).roundToInt().coerceAtLeast(1)
        fm.ascent = -h
        fm.top = -h
        fm.descent = 0
        fm.bottom = 0
    }

    override fun draw(
        canvas: Canvas, text: CharSequence?, start: Int, end: Int,
        x: Float, top: Int, y: Int, bottom: Int, paint: Paint,
    ) = table.draw(canvas, row, x, top, bottom, drawTop)

    override fun drawBackground(
        canvas: Canvas, paint: Paint, left: Int, right: Int, top: Int, baseline: Int, bottom: Int,
        text: CharSequence, start: Int, end: Int, lineNumber: Int,
    ) = table.drawBackground(canvas, row, left, top, bottom)

    /** How many cells the row has in the text (it may be fewer than the table has columns). */
    val cellCount: Int get() = cellEnds.size

    /** Where to put the cursor (relative to the line start) for a tap at [x] in the rendered row. */
    fun offsetForX(x: Float): Int {
        if (row < 0 || cellEnds.isEmpty()) return 0
        return cellEnds[table.columnAt(x).coerceAtMost(cellEnds.size - 1)]
    }
}
