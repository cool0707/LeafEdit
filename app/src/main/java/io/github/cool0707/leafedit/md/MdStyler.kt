package io.github.cool0707.leafedit.md

import android.graphics.Typeface
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.TextUtils
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Applies Markdown styling to a [Spannable] as spans, Obsidian "Live Preview" style: syntax markers
 * are collapsed except on the line the cursor is on. Styling is per line and incremental, so typing
 * only touches the edited line (plus following lines when a code fence opens or closes).
 */
class MdStyler(private val host: Host) {

    interface Host {
        /** Paint used for measuring list prefixes. */
        fun measurePaint(): TextPaint
        fun tabWidthPx(): Float
        fun densityPx(dp: Float): Float
        fun textColor(): Int
        fun lineSpacingMultiplier(): Float
        /** Width available to a table (the text column), or 0 while it is not known yet. */
        fun tableWidthPx(): Int
        /** The picture an embed with this source refers to (loaded in the background). */
        fun image(spec: String): MdImage
        /** Short text shown in place of a picture in the given [MdImage.state]. */
        fun imageStatus(state: Int): String
        /** A picture is on screen without its pixels: decode it for a display width of [widthPx]. */
        fun requestBitmap(image: MdImage, widthPx: Int)
        /**
         * Accent colour for text and small marks at the height [y] of the text layout. It depends
         * on where that is on screen: yellow-green at the top of the window, green at the bottom.
         */
        fun accentInkAt(y: Int): Int
        /** Like [accentInkAt], for filled shapes. */
        fun accentFillAt(y: Int): Int
    }

    class Colors(
        @JvmField val marker: Int,
        @JvmField val secondary: Int,
        @JvmField val link: Int,
        @JvmField val tag: Int,
        @JvmField val codeBg: Int,
        @JvmField val highlight: Int,
        @JvmField val quoteBar: Int,
        @JvmField val rule: Int,
        @JvmField val onAccent: Int,
        /** Filled accent shapes run from [accentStart] (top of the window) to [accentEnd] (bottom). */
        @JvmField val accentStart: Int,
        @JvmField val accentEnd: Int,
        /** The same for accent-coloured text and small marks. */
        @JvmField val inkStart: Int,
        @JvmField val inkEnd: Int,
    )

    var colors: Colors = Colors(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
    var mode: Int = MODE_LIVE

    private val toks = ArrayList<MdTok>(32)
    private val cellToks = ArrayList<MdTok>(8)
    private val imageToks = ArrayList<MdTok>(4)

    /**
     * A table cell that is edited in place: its row stays rendered, and the editor puts a text
     * field over the cell. [mark] is a span on the text at the start of the row's line; [text] is
     * what the field holds, which the table measures in place of the cell's own text.
     */
    class CellEdit(@JvmField val mark: Any, @JvmField val column: Int, @JvmField var text: CharSequence)

    var cellEdit: CellEdit? = null

    /** While set, lines that get revealed show their source even when they are table rows. */
    private var revealSource = false

    /** Set by [styleLine]: -1 = not a table line, 0 = table row, 1 = delimiter row. */
    private var lineTable = -1
    private val block = ArrayList<TableLineInfo>()

    private class TableLineInfo(@JvmField val ls: Int, @JvmField val le: Int, @JvmField val delimiter: Boolean)

    /** Styles a whole text that carries no Markdown spans yet. */
    fun styleAll(text: Spannable, cursor: Int) {
        val len = text.length
        var state = LineState.NONE
        var ls = 0
        block.clear()
        while (true) {
            val le = lineEnd(text, ls)
            state = styleLine(text, ls, le, state, isRevealed(ls, le, cursor))
            if (lineTable >= 0) {
                block.add(TableLineInfo(ls, le, lineTable == 1))
            } else if (block.isNotEmpty()) {
                renderBlock(text)
            }
            if (le >= len) break
            ls = le + 1
        }
        if (block.isNotEmpty()) renderBlock(text)
    }

    /**
     * Re-styles the lines touched by an edit covering [from, to] (offsets in the new text) and any
     * following lines whose block state changed. Returns false when too many lines are affected;
     * the caller should then rebuild the styling from scratch.
     */
    fun restyle(text: Spannable, from: Int, to: Int, cursor: Int): Boolean {
        val len = text.length
        var ls = lineStart(text, from.coerceIn(0, len))
        val target = lineEnd(text, to.coerceIn(0, len))
        val first = ls
        var last = ls
        var state = stateBefore(text, ls)
        var count = 0
        while (true) {
            val le = lineEnd(text, ls)
            if (ls > target && oldStateBefore(text, ls) == state) break
            if (++count > MAX_INCREMENTAL_LINES) return false
            clearRange(text, ls, le)
            state = styleLine(text, ls, le, state, isRevealed(ls, le, cursor))
            last = ls
            if (le >= len) break
            ls = le + 1
        }
        updateTables(text, first, last)
        return true
    }

    /**
     * Moves the "revealed" line to the one containing [cursor] (-1: none). Live mode only. With
     * [source], a table row is shown as its source text too, instead of staying rendered.
     */
    fun updateReveal(text: Spannable, cursor: Int, source: Boolean = false) {
        if (mode != MODE_LIVE) return
        val len = text.length
        val target = if (cursor in 0..len) lineStart(text, cursor) else -1
        var have = false
        revealSource = source
        try {
            for (sp in text.getSpans(0, len, MdReveal::class.java)) {
                val a = text.getSpanStart(sp)
                if (a < 0) continue
                // A row shown as source stays that way for as long as the cursor is on it.
                if (a == target && !have && (sp.source || !source)) {
                    have = true
                    continue
                }
                restyleLineAt(text, a, false)
            }
            if (!have && target >= 0) restyleLineAt(text, target, true)
        } finally {
            revealSource = false
        }
    }

    /** Renders the table around [pos] again (the cell being edited changed). */
    fun refreshTable(text: Spannable, pos: Int) {
        if (pos < 0 || pos > text.length) return
        val ls = lineStart(text, pos)
        if (tableLineAt(text, ls) != null) updateTables(text, ls, ls)
    }

    /** Hides the syntax on every revealed line (used when entering reading mode). */
    fun hideAll(text: Spannable) {
        for (sp in text.getSpans(0, text.length, MdReveal::class.java)) {
            val a = text.getSpanStart(sp)
            if (a >= 0) restyleLineAt(text, a, false)
        }
    }

    private fun restyleLineAt(text: Spannable, pos: Int, reveal: Boolean) {
        val ls = lineStart(text, pos)
        val le = lineEnd(text, ls)
        val state = stateBefore(text, ls)
        clearRange(text, ls, le)
        styleLine(text, ls, le, state, reveal)
        if (lineTable >= 0) updateTables(text, ls, ls)
    }

    private fun isRevealed(ls: Int, le: Int, cursor: Int): Boolean = when (mode) {
        MODE_SOURCE -> true
        MODE_LIVE -> cursor in ls..le
        else -> false
    }

    private fun stateBefore(text: Spannable, ls: Int): LineState {
        if (ls <= 0) return LineState.NONE
        for (sp in text.getSpans(ls - 1, ls - 1, MdCodeLine::class.java)) {
            if (text.getSpanStart(sp) < ls && text.getSpanEnd(sp) == ls) return sp.after
        }
        return LineState.NONE
    }

    private fun oldStateBefore(text: Spannable, ls: Int): LineState {
        for (sp in text.getSpans(ls, ls, MdCodeLine::class.java)) {
            if (text.getSpanStart(sp) == ls) return sp.before
        }
        return LineState.NONE
    }

    /** Removes the styler's spans from the line [rs, re] (re = offset of its line break or text end). */
    private fun clearRange(text: Spannable, rs: Int, re: Int) {
        // Query up to and including the line break: after a deletion a line-level span may have
        // shrunk to cover nothing but this line's break.
        val qe = if (re < text.length) re + 1 else re
        for (sp in text.getSpans(rs, qe, MdSpan::class.java)) {
            val a = text.getSpanStart(sp)
            val b = text.getSpanEnd(sp)
            if (a < rs && b <= rs) continue // belongs to the previous line (its span ends after the line break)
            if (a > re) continue // belongs to the next line
            text.removeSpan(sp)
        }
    }

    private fun styleLine(text: Spannable, ls: Int, le: Int, before: LineState, reveal: Boolean): LineState {
        val toks = toks
        toks.clear()
        lineTable = -1
        val after = MdParser.parseLine(text, ls, le, before, ls == 0, toks)
        // Line-level spans include the line break so that empty lines are covered too.
        val pe = if (le < text.length) le + 1 else le
        val c = colors
        if (reveal && mode == MODE_LIVE) text.setSpan(MdReveal(revealSource), ls, pe, LINE)
        var indent = 0
        var table = false
        for (i in 0 until toks.size) {
            val tk = toks[i]
            val a = tk.start
            val b = tk.end
            when (tk.kind) {
                MdTok.HEADING -> {
                    inline(text, MdSize(HEADING_SIZES[tk.arg.coerceIn(1, 6)]), a, b)
                    inline(text, MdStyle(Typeface.BOLD), a, b)
                }
                MdTok.CALLOUT -> {
                    inline(text, MdStyle(Typeface.BOLD), a, b)
                    inline(text, MdAccent(), a, b)
                }
                MdTok.CODE_LINE -> {
                    text.setSpan(MdCodeLine(before, after, c.codeBg), ls, pe, LINE)
                    inline(text, MdMono(), a, b)
                    val front = before.kind == LineState.K_FRONT || after.kind == LineState.K_FRONT
                    if (tk.arg != MdTok.FENCE_BODY) inline(text, MdColor(c.marker), a, b)
                    else if (front) inline(text, MdColor(c.secondary), a, b)
                }
                MdTok.QUOTE -> {
                    val step = host.densityPx(14f).roundToInt()
                    indent += tk.arg * step
                    text.setSpan(MdQuote(tk.arg, step, host.densityPx(3f).roundToInt(), c.quoteBar), ls, pe, LINE)
                }
                MdTok.BULLET -> if (reveal) inline(text, MdAccent(), a, b) else inline(text, MdBullet(), a, b)
                MdTok.ORDERED -> inline(text, MdAccent(), a, b)
                MdTok.TAG -> inline(text, MdAccent(), a, b)
                MdTok.TASK_PREFIX -> if (reveal) inline(text, MdColor(c.marker), a, b) else inline(text, MdHidden(), a, b)
                MdTok.CHECKBOX ->
                    if (reveal) inline(text, MdColor(c.marker), a, b)
                    else inline(text, MdCheckbox(tk.arg == 1, c.secondary, c.onAccent), a, b)
                MdTok.TASK_DONE -> {
                    inline(text, MdStrike(), a, b)
                    inline(text, MdColor(c.secondary), a, b)
                }
                MdTok.HR ->
                    if (reveal) inline(text, MdColor(c.marker), a, b)
                    else inline(text, MdHr(c.rule, host.densityPx(1.5f)), a, b)
                MdTok.TABLE -> {
                    table = true
                    inline(text, MdMono(), a, b)
                    // Tables inside block quotes stay as source text.
                    if (a == ls) {
                        lineTable = tk.arg
                        text.setSpan(MdTableLine(tk.arg == 1), ls, pe, LINE)
                    }
                }
                MdTok.HANG -> {
                    val w = hangWidth(text, ls, tk, reveal)
                    indent += w
                    text.setSpan(MdHang(w), ls, pe, LINE)
                }
                MdTok.IMAGE ->
                    // Pictures are not shown in source mode or inside table rows.
                    if (mode == MODE_SOURCE || table) {
                        inline(text, MdColor(c.marker), a, b)
                    } else {
                        if (reveal) inline(text, MdColor(c.marker), a, b) else inline(text, MdHidden(), a, b)
                        imageToks.add(tk)
                    }
                else -> styleInline(text, tk, reveal)
            }
        }
        if (imageToks.isNotEmpty()) {
            val im = imageToks
            val n = im.size
            text.setSpan(
                MdImageLine(
                    host, Array(n) { host.image(im[it].data ?: "") }, IntArray(n) { im[it].arg },
                    Array(n) { imageLabel(im[it]) }, !reveal && onlyImages(text, ls, le), indent, c,
                ),
                ls, pe, LINE,
            )
            im.clear()
        }
        return after
    }

    /** True when the line shows nothing but pictures once its syntax is hidden. */
    private fun onlyImages(text: CharSequence, ls: Int, le: Int): Boolean {
        var i = ls
        outer@ while (i < le) {
            if (text[i] == ' ' || text[i] == '\t') {
                i++
                continue
            }
            for (k in 0 until toks.size) {
                val tk = toks[k]
                if ((tk.kind == MdTok.IMAGE || tk.kind == MdTok.MARK) && i >= tk.start && i < tk.end) {
                    i = tk.end
                    continue@outer
                }
            }
            return false
        }
        return true
    }

    /** What to call a picture while it cannot be shown: its alt text, or else its file name. */
    private fun imageLabel(tk: MdTok): String {
        var s = tk.extra ?: ""
        if (s.isEmpty()) {
            val src = tk.data ?: ""
            if (!src.startsWith("data:")) s = src.substring(src.lastIndexOf('/') + 1)
        }
        return if (s.length > 40) s.substring(0, 39) + "…" else s
    }

    /** Applies an inline token (emphasis, code, links, ...). */
    private fun styleInline(text: Spannable, tk: MdTok, reveal: Boolean) {
        val a = tk.start
        val b = tk.end
        val c = colors
        when (tk.kind) {
            MdTok.MARK -> if (reveal) inline(text, MdColor(c.marker), a, b) else inline(text, MdHidden(), a, b)
            MdTok.DIM, MdTok.IMAGE -> inline(text, MdColor(c.marker), a, b)
            MdTok.BOLD -> inline(text, MdStyle(Typeface.BOLD), a, b)
            MdTok.ITALIC -> inline(text, MdStyle(Typeface.ITALIC), a, b)
            MdTok.STRIKE -> inline(text, MdStrike(), a, b)
            MdTok.HIGHLIGHT -> inline(text, MdBg(c.highlight), a, b)
            MdTok.CODE -> {
                inline(text, MdMono(), a, b)
                inline(text, MdBg(c.codeBg), a, b)
            }
            MdTok.LINK -> {
                inline(text, MdColor(c.link), a, b)
                inline(text, MdLink(tk.data ?: ""), a, b)
            }
            MdTok.WIKILINK -> inline(text, MdColor(c.link), a, b)
            MdTok.TAG -> inline(text, MdColor(c.tag), a, b)
            MdTok.FOOTNOTE -> {
                inline(text, MdColor(c.link), a, b)
                inline(text, MdSize(0.85f), a, b)
            }
        }
    }

    // ---- tables ----

    private fun tableLineAt(text: Spannable, ls: Int): MdTableLine? {
        for (sp in text.getSpans(ls, ls, MdTableLine::class.java)) if (text.getSpanStart(sp) == ls) return sp
        return null
    }

    private fun <T> startsAt(text: Spannable, ls: Int, type: Class<T>): Boolean {
        for (sp in text.getSpans(ls, ls, type)) if (text.getSpanStart(sp) == ls) return true
        return false
    }

    /**
     * Second pass after the lines from the one at [first] to the one at [last] were re-styled:
     * tables depend on all of their lines (column count and widths), so every table touching or
     * adjoining those lines is rendered again.
     */
    private fun updateTables(text: Spannable, first: Int, last: Int) {
        val len = text.length
        var s = lineStart(text, first)
        while (s > 0) {
            val p = lineStart(text, s - 1)
            if (tableLineAt(text, p) == null) break
            s = p
        }
        var e = lineEnd(text, last)
        while (e < len && tableLineAt(text, e + 1) != null) e = lineEnd(text, e + 1)
        block.clear()
        var ls = s
        while (true) {
            val le = lineEnd(text, ls)
            val tl = tableLineAt(text, ls)
            if (tl != null) block.add(TableLineInfo(ls, le, tl.delimiter))
            else if (block.isNotEmpty()) renderBlock(text)
            if (le >= e) break
            ls = le + 1
        }
        if (block.isNotEmpty()) renderBlock(text)
    }

    /** Renders (or un-renders) the run of consecutive table lines collected in [block], then clears it. */
    private fun renderBlock(text: Spannable) {
        val rows = block
        val table = if (mode == MODE_SOURCE) null else buildTable(text, rows)
        var prevRendered = false
        for (i in 0 until rows.size) {
            val r = rows[i]
            var reveal: MdReveal? = null
            for (sp in text.getSpans(r.ls, r.ls, MdReveal::class.java)) if (text.getSpanStart(sp) == r.ls) reveal = sp
            val revealed = mode == MODE_SOURCE || reveal != null
            // The row the cursor is on stays rendered: its cells are edited one at a time.
            if (table != null && mode != MODE_SOURCE && reveal?.source != true) {
                clearRange(text, r.ls, r.le)
                val pe = if (r.le < text.length) r.le + 1 else r.le
                if (reveal != null) text.setSpan(MdReveal(), r.ls, pe, LINE)
                text.setSpan(MdTableLine(r.delimiter), r.ls, pe, LINE)
                val row = if (i == 0) 0 else if (i == 1) -1 else i - 1
                val cells = if (i == 1) NO_CELLS else MdParser.splitTableRow(text, r.ls, r.le)
                val ends = IntArray(cells.size / 2) { cells[2 * it + 1] - r.ls }
                text.setSpan(
                    MdTableRow(table, row, !prevRendered, ends, host.lineSpacingMultiplier()),
                    r.ls, r.le, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
                prevRendered = true
            } else {
                if (startsAt(text, r.ls, MdTableRow::class.java)) {
                    // Was rendered: bring the source styling of the line back.
                    clearRange(text, r.ls, r.le)
                    val outer = revealSource
                    revealSource = reveal?.source == true
                    styleLine(text, r.ls, r.le, LineState.NONE, revealed)
                    revealSource = outer
                }
                prevRendered = false
            }
        }
        rows.clear()
    }

    /** The table made of [rows], or null when they do not form one (header row + delimiter row). */
    private fun buildTable(text: Spannable, rows: List<TableLineInfo>): MdTable? {
        if (rows.size < 2 || rows.size > MAX_TABLE_LINES || rows[0].delimiter || !rows[1].delimiter) return null
        val aligns = MdParser.tableAlignments(text, rows[1].ls, rows[1].le) ?: return null
        val n = aligns.size
        val header = MdParser.splitTableRow(text, rows[0].ls, rows[0].le)
        if (header.size / 2 != n) return null
        val ce = cellEdit
        val editLine = if (ce != null && ce.column < n) text.getSpanStart(ce.mark) else -1
        var editRow = -1
        val cells = Array(rows.size - 1) { k ->
            val r = rows[if (k == 0) 0 else k + 1]
            val offs = if (k == 0) header else MdParser.splitTableRow(text, r.ls, r.le)
            val editing = ce != null && r.ls == editLine
            if (editing) editRow = k
            Array<CharSequence>(n) { c ->
                if (editing && c == ce!!.column) editText(ce.text, k == 0)
                else if (2 * c + 1 < offs.size) cellText(text, offs[2 * c], offs[2 * c + 1], k == 0) else ""
            }
        }
        return MdTable(host, cells, aligns, colors.rule, colors.codeBg, editRow, if (editRow >= 0) ce!!.column else -1, colors.inkEnd)
    }

    /** The text of the cell being edited, as its text field shows it: the plain source. */
    private fun editText(text: CharSequence, header: Boolean): CharSequence {
        val sb = SpannableStringBuilder(text.toString())
        if (header) sb.setSpan(MdStyle(Typeface.BOLD), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return sb
    }

    private fun cellText(text: CharSequence, a: Int, b: Int, header: Boolean): CharSequence {
        if (a >= b) return ""
        val sb = SpannableStringBuilder(TextUtils.substring(text, a, b))
        val toks = cellToks
        toks.clear()
        MdParser.parseInline(sb, 0, sb.length, toks)
        for (i in 0 until toks.size) styleInline(sb, toks[i], false)
        if (header) sb.setSpan(MdStyle(Typeface.BOLD), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        // "<br>" is the usual way to break a line inside a cell.
        var i = TextUtils.indexOf(sb, "<br")
        while (i >= 0) {
            var j = i + 3
            while (j < sb.length && sb[j] == ' ') j++
            if (j < sb.length && sb[j] == '/') j++
            if (j < sb.length && sb[j] == '>') {
                sb.replace(i, j + 1, "\n")
                i = TextUtils.indexOf(sb, "<br", i + 1)
            } else {
                i = TextUtils.indexOf(sb, "<br", i + 3)
            }
        }
        return sb
    }

    private fun inline(text: Spannable, span: Any, a: Int, b: Int) {
        if (b > a) text.setSpan(span, a, b, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    /** Width in pixels of a list item's prefix as displayed, i.e. how far wrapped lines are indented. */
    private fun hangWidth(text: Spannable, ls: Int, tk: MdTok, reveal: Boolean): Int {
        val p = host.measurePaint()
        val space = p.measureText(" ")
        val tab = host.tabWidthPx().coerceAtLeast(1f)
        var x = 0f
        if (reveal && tk.start > ls) x += p.measureText(text, ls, tk.start)
        var i = tk.start
        while (i < tk.end) {
            val ch = text[i]
            x = if (ch == '\t') (floor(x / tab) + 1f) * tab else if (ch == ' ') x + space else break
            i++
        }
        var hidden = false
        var box = -1
        for (k in 0 until toks.size) {
            val o = toks[k]
            if (o.kind == MdTok.TASK_PREFIX) hidden = true
            else if (o.kind == MdTok.CHECKBOX) box = o.start
        }
        if (reveal || box < 0) {
            if (tk.end > i) x += p.measureText(text, i, tk.end)
        } else {
            if (!hidden && box > i) x += p.measureText(text, i, box)
            x += MdCheckbox.widthFor(p.textSize)
            if (tk.end > box + 3) x += p.measureText(text, box + 3, tk.end)
        }
        return x.roundToInt()
    }

    companion object {
        /** Syntax hidden except on the cursor line. */
        const val MODE_LIVE = 0
        /** All syntax visible (still styled). */
        const val MODE_SOURCE = 1
        /** All syntax hidden; the text is not editable. */
        const val MODE_READING = 2

        private const val MAX_INCREMENTAL_LINES = 400
        /** Longer tables stay as source text: every edit lays the whole table out again. */
        private const val MAX_TABLE_LINES = 300
        private val NO_CELLS = IntArray(0)
        private const val LINE = Spanned.SPAN_INCLUSIVE_EXCLUSIVE
        private val HEADING_SIZES = floatArrayOf(1f, 1.6f, 1.4f, 1.25f, 1.12f, 1.05f, 1f)

        fun lineStart(text: CharSequence, pos: Int): Int =
            if (pos <= 0) 0 else TextUtils.lastIndexOf(text, '\n', pos - 1) + 1

        fun lineEnd(text: CharSequence, pos: Int): Int {
            val i = TextUtils.indexOf(text, '\n', pos)
            return if (i < 0) text.length else i
        }
    }
}
