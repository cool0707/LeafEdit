package io.github.cool0707.leafedit.md

import android.text.Editable
import android.text.Spanned
import android.text.TextUtils
import io.github.cool0707.leafedit.EditorView

/** Markdown editing commands (toolbar buttons, keyboard shortcuts, smart Enter). */
object MdActions {
    private val LIST_RE = Regex("^((?:[ \\t]{0,3}>[ ]?)*[ \\t]*)([-*+]|(\\d{1,9})([.)]))([ \\t]+)(\\[.\\](?:[ \\t]+|$))?(.*)$")
    private val QUOTE_RE = Regex("^((?:[ \\t]{0,3}>[ ]?)+)(.*)$")
    private val HEADING_RE = Regex("^( {0,3})(#{1,6})[ \\t]+")
    private val UL_RE = Regex("^([ \\t]*)([-*+])[ \\t]+")
    private val OL_RE = Regex("^([ \\t]*)(\\d{1,9})[.)][ \\t]+")
    private val TASK_RE = Regex("^([ \\t]*)([-*+]|\\d{1,9}[.)])[ \\t]+\\[(.)\\](?:[ \\t]+|$)")

    private fun lineStart(t: CharSequence, pos: Int) = MdStyler.lineStart(t, pos)
    private fun lineEnd(t: CharSequence, pos: Int) = MdStyler.lineEnd(t, pos)

    fun isListLine(t: CharSequence, pos: Int): Boolean {
        val ls = lineStart(t, pos)
        val line = TextUtils.substring(t, ls, lineEnd(t, ls))
        return UL_RE.find(line) != null || OL_RE.find(line) != null
    }

    /**
     * Called right after the user typed a line break at [nl]: continues the list / quote of the
     * previous line, or ends it when the previous item was empty.
     */
    fun continueList(v: EditorView, t: Editable, nl: Int) {
        val ls = lineStart(t, nl)
        val line = TextUtils.substring(t, ls, nl)
        val restEnd = lineEnd(t, nl + 1)
        val restEmpty = restEnd == nl + 1
        var prefix: String? = null
        var contentEmpty = false
        val m = LIST_RE.matchEntire(line)
        if (m != null) {
            val g = m.groupValues
            contentEmpty = g[7].isEmpty()
            val marker = if (g[3].isNotEmpty()) "${(g[3].toLongOrNull() ?: 0L) + 1}${g[4]}" else g[2]
            prefix = g[1] + marker + g[5] + (if (g[6].isNotEmpty()) "[ ] " else "")
        } else {
            val q = QUOTE_RE.matchEntire(line)
            if (q != null) {
                contentEmpty = q.groupValues[2].isBlank()
                prefix = q.groupValues[1]
            }
        }
        if (prefix == null) return
        v.undo.mergeNextIntoPrevious()
        if (contentEmpty) {
            // Enter on an empty item ends the list: drop the marker instead of adding another one.
            if (restEmpty) t.delete(ls, nl + 1)
        } else {
            t.insert(nl + 1, prefix)
        }
    }

    // ---- tables ----

    private fun tableLineAt(t: Spanned, ls: Int): MdTableLine? {
        for (sp in t.getSpans(ls, ls, MdTableLine::class.java)) if (t.getSpanStart(sp) == ls) return sp
        return null
    }

    /**
     * Index of the line at [ls] within its table (0 = header, 1 = delimiter row, ...), or -1 when
     * the line is not part of a well-formed table.
     */
    private fun tableRowIndex(t: Spanned, ls: Int): Int {
        if (tableLineAt(t, ls) == null) return -1
        var first = ls
        var second = -1
        var index = 0
        while (first > 0) {
            val p = lineStart(t, first - 1)
            if (tableLineAt(t, p) == null) break
            second = first
            first = p
            index++
        }
        if (second < 0) {
            val e = lineEnd(t, first)
            if (e >= t.length) return -1
            second = e + 1
        }
        val head = tableLineAt(t, first) ?: return -1
        val delim = tableLineAt(t, second) ?: return -1
        return if (!head.delimiter && delim.delimiter) index else -1
    }

    private fun emptyRow(cells: Int): String = "|" + "  |".repeat(cells)

    /**
     * Called right after the user typed a line break at [nl], at the end of a table line: adds an
     * empty row, removes the row when it was left empty, or completes a freshly typed header row
     * into a table. Returns false when the line break has nothing to do with a table.
     */
    fun continueTable(v: EditorView, t: Editable, nl: Int): Boolean {
        val ls = lineStart(t, nl)
        if (tableLineAt(t, ls) == null) return false
        if (lineEnd(t, nl + 1) != nl + 1) return false // line break in the middle of a row
        val cells = MdParser.splitTableRow(t, ls, nl)
        val n = cells.size / 2
        if (n == 0) return false
        val index = tableRowIndex(t, ls)
        val nextIsTable = nl + 2 <= t.length && nl + 1 < t.length && tableLineAt(t, nl + 2) != null
        if (index >= 1) {
            var blank = index >= 2
            for (c in 0 until n) if (cells[2 * c] != cells[2 * c + 1]) blank = false
            v.undo.mergeNextIntoPrevious()
            if (blank && !nextIsTable) {
                // Enter on an empty last row ends the table.
                t.delete(ls, nl + 1)
            } else {
                t.insert(nl + 1, emptyRow(n))
                v.setSelection(nl + 3)
            }
            return true
        }
        // A lone "| a | b |" line: turn it into a table by adding the delimiter row and a first row.
        val alone = (ls == 0 || tableLineAt(t, lineStart(t, ls - 1)) == null) && !nextIsTable
        if (alone && n >= 2 && t[nl - 1] == '|') {
            val delim = "|" + " --- |".repeat(n)
            v.undo.mergeNextIntoPrevious()
            t.insert(nl + 1, delim + "\n" + emptyRow(n))
            v.setSelection(nl + 1 + delim.length + 1 + 2)
            return true
        }
        return false
    }

    /**
     * Tab / Shift+Tab inside a table: moves the cursor to the next / previous cell. Tab in the last
     * cell of the table adds a row. Returns false when the cursor is not in a table.
     */
    fun tableTab(v: EditorView, forward: Boolean): Boolean {
        val t = v.text
        val pos = v.selectionStart
        val ls = lineStart(t, pos)
        val index = tableRowIndex(t, ls)
        if (index < 0) return false
        val le = lineEnd(t, ls)
        val cells = MdParser.splitTableRow(t, ls, le)
        val n = cells.size / 2
        var cur = n
        for (c in 0 until n) {
            if (pos <= cells[2 * c + 1]) { cur = c; break }
        }
        if (index == 1) cur = if (forward) n else -1 // the delimiter row has no cells to stop at
        if (forward) {
            if (cur + 1 < n) {
                v.setSelection(cells[2 * (cur + 1) + 1])
                return true
            }
            var next = if (le < t.length) le + 1 else -1
            if (next >= 0 && tableLineAt(t, next)?.delimiter == true) {
                val e = lineEnd(t, next)
                next = if (e < t.length) e + 1 else -1
            }
            if (next >= 0 && tableLineAt(t, next) != null) {
                val c2 = MdParser.splitTableRow(t, next, lineEnd(t, next))
                v.setSelection(if (c2.size >= 2) c2[1] else lineEnd(t, next))
            } else if (!v.readOnly) {
                val end = if (next >= 0) next - 1 else t.length
                t.insert(end, "\n" + emptyRow(maxOf(n, 1)))
                v.setSelection(end + 3)
            }
            return true
        }
        if (cur - 1 >= 0 && cur - 1 < n) {
            v.setSelection(cells[2 * (cur - 1) + 1])
            return true
        }
        var prev = if (ls > 0) lineStart(t, ls - 1) else -1
        if (prev >= 0 && tableLineAt(t, prev)?.delimiter == true) prev = if (prev > 0) lineStart(t, prev - 1) else -1
        if (prev >= 0 && tableLineAt(t, prev) != null) {
            val c2 = MdParser.splitTableRow(t, prev, lineEnd(t, prev))
            v.setSelection(if (c2.size >= 2) c2[c2.size - 1] else lineEnd(t, prev))
        }
        return true
    }

    // ---- table commands (rows, columns, alignment) ----

    /** A well-formed table: the starts of its lines (header, delimiter row, body rows). */
    private class Table(@JvmField val lines: IntArray, @JvmField val columns: Int) {
        val start: Int get() = lines[0]
    }

    private fun tableAround(t: Spanned, pos: Int): Table? {
        var first = lineStart(t, pos)
        if (tableLineAt(t, first) == null) return null
        while (first > 0) {
            val p = lineStart(t, first - 1)
            if (tableLineAt(t, p) == null) break
            first = p
        }
        val starts = ArrayList<Int>()
        var ls = first
        while (true) {
            starts.add(ls)
            val le = lineEnd(t, ls)
            if (le >= t.length || tableLineAt(t, le + 1) == null) break
            ls = le + 1
        }
        if (starts.size < 2) return null
        if (tableLineAt(t, starts[0])!!.delimiter || !tableLineAt(t, starts[1])!!.delimiter) return null
        val aligns = MdParser.tableAlignments(t, starts[1], lineEnd(t, starts[1])) ?: return null
        return Table(starts.toIntArray(), aligns.size)
    }

    /** The source texts of the cells on the line at [ls], filled up to [columns] cells. */
    private fun rowCells(t: CharSequence, ls: Int, columns: Int): ArrayList<String> {
        val offs = MdParser.splitTableRow(t, ls, lineEnd(t, ls))
        val out = ArrayList<String>(maxOf(columns, offs.size / 2) + 1)
        for (c in 0 until offs.size / 2) out.add(TextUtils.substring(t, offs[2 * c], offs[2 * c + 1]))
        while (out.size < columns) out.add("")
        return out
    }

    private fun rowText(cells: List<String>): String {
        val sb = StringBuilder("|")
        for (c in cells) sb.append(if (c.isEmpty()) "  |" else " $c |")
        return sb.toString()
    }

    private fun lineIndex(table: Table, ls: Int): Int {
        for (i in table.lines.indices) if (table.lines[i] == ls) return i
        return -1
    }

    private fun columnAt(t: CharSequence, ls: Int, pos: Int, columns: Int): Int {
        val offs = MdParser.splitTableRow(t, ls, lineEnd(t, ls))
        val n = offs.size / 2
        var col = n - 1
        for (c in 0 until n) {
            if (pos <= offs[2 * c + 1]) { col = c; break }
        }
        return col.coerceIn(0, columns - 1)
    }

    /** Puts the cursor into cell [col] of the table line that starts at [ls]. */
    private fun selectCell(v: EditorView, ls: Int, col: Int) {
        val t = v.text
        val p = ls.coerceIn(0, t.length)
        val le = lineEnd(t, p)
        val offs = MdParser.splitTableRow(t, p, le)
        v.setSelection(if (2 * col + 1 < offs.size) offs[2 * col + 1] else if (offs.size >= 2) offs[offs.size - 1] else le)
    }

    /** Adds an empty row above or below the row the cursor is in. */
    fun tableInsertRow(v: EditorView, below: Boolean) {
        val t = v.text
        val pos = v.selectionStart
        val table = tableAround(t, pos) ?: return
        val ls = lineStart(t, pos)
        val i = lineIndex(table, ls)
        if (i < 0) return
        val col = if (i == 1) 0 else columnAt(t, ls, pos, table.columns)
        val empty = emptyRow(table.columns)
        if (i >= 2) {
            if (below) {
                val le = lineEnd(t, ls)
                t.insert(le, "\n" + empty)
                selectCell(v, le + 1, col)
            } else {
                t.insert(ls, empty + "\n")
                selectCell(v, ls, col)
            }
            return
        }
        if (below) {
            // Below the header: the first row of the body.
            val de = lineEnd(t, table.lines[1])
            t.insert(de, "\n" + empty)
            selectCell(v, de + 1, col)
        } else {
            // Above the header: an empty header, and the old one becomes the first row of the body.
            val hs = table.lines[0]
            val ds = table.lines[1]
            val header = TextUtils.substring(t, hs, lineEnd(t, hs))
            val delim = TextUtils.substring(t, ds, lineEnd(t, ds))
            t.replace(hs, lineEnd(t, ds), empty + "\n" + delim + "\n" + header)
            selectCell(v, hs, col)
        }
    }

    /** Removes the row the cursor is in. Without its header, the first row of the body becomes the header. */
    fun tableDeleteRow(v: EditorView) {
        val t = v.text
        val pos = v.selectionStart
        val table = tableAround(t, pos) ?: return
        val ls = lineStart(t, pos)
        val i = lineIndex(table, ls)
        if (i < 0) return
        val col = if (i == 1) 0 else columnAt(t, ls, pos, table.columns)
        val last = table.lines[table.lines.size - 1]
        if (i >= 2) {
            val le = lineEnd(t, ls)
            if (ls == last) {
                t.delete(ls - 1, le)
                selectCell(v, table.lines[i - 1], col)
            } else {
                t.delete(ls, le + 1)
                selectCell(v, ls, col)
            }
            return
        }
        val hs = table.lines[0]
        if (table.lines.size == 2) {
            // Nothing but the header: the table goes, an empty line stays.
            t.delete(hs, lineEnd(t, last))
            v.setSelection(hs)
            return
        }
        val ds = table.lines[1]
        val bs = table.lines[2]
        val body = TextUtils.substring(t, bs, lineEnd(t, bs))
        val delim = TextUtils.substring(t, ds, lineEnd(t, ds))
        t.replace(hs, lineEnd(t, bs), body + "\n" + delim)
        selectCell(v, hs, col)
    }

    /** Writes the table again with [change] applied to the cells of each of its lines. */
    private fun rewriteColumns(
        v: EditorView, table: Table, rowIndex: Int, toColumn: Int,
        change: (cells: ArrayList<String>, delimiter: Boolean) -> Unit,
    ) {
        val t = v.text
        val sb = StringBuilder()
        for (k in table.lines.indices) {
            val cells = rowCells(t, table.lines[k], table.columns)
            change(cells, k == 1)
            if (k > 0) sb.append('\n')
            sb.append(rowText(cells))
        }
        val start = table.start
        t.replace(start, lineEnd(t, table.lines[table.lines.size - 1]), sb)
        var ls = start
        for (k in 0 until rowIndex) ls = lineEnd(t, ls) + 1
        selectCell(v, ls, toColumn)
    }

    /** Adds an empty column to the left or right of the one the cursor is in. */
    fun tableInsertColumn(v: EditorView, right: Boolean) {
        val t = v.text
        val pos = v.selectionStart
        val table = tableAround(t, pos) ?: return
        val ls = lineStart(t, pos)
        val i = lineIndex(table, ls)
        if (i < 0) return
        val at = (if (i == 1) 0 else columnAt(t, ls, pos, table.columns)) + (if (right) 1 else 0)
        rewriteColumns(v, table, if (i == 1) 0 else i, at) { cells, delimiter -> cells.add(at, if (delimiter) "---" else "") }
    }

    /** Removes the column the cursor is in (and the table with its last column). */
    fun tableDeleteColumn(v: EditorView) {
        val t = v.text
        val pos = v.selectionStart
        val table = tableAround(t, pos) ?: return
        val ls = lineStart(t, pos)
        val i = lineIndex(table, ls)
        if (i < 0) return
        if (table.columns <= 1) {
            t.delete(table.start, lineEnd(t, table.lines[table.lines.size - 1]))
            v.setSelection(table.start)
            return
        }
        val col = if (i == 1) 0 else columnAt(t, ls, pos, table.columns)
        rewriteColumns(v, table, if (i == 1) 0 else i, minOf(col, table.columns - 2)) { cells, _ -> cells.removeAt(col) }
    }

    /**
     * Aligns the column the cursor is in: [align] is 1 = left, 2 = center, 3 = right. Choosing
     * the alignment the column already has takes it away again.
     */
    fun tableAlign(v: EditorView, align: Int) {
        val t = v.text
        val pos = v.selectionStart
        val table = tableAround(t, pos) ?: return
        val ls = lineStart(t, pos)
        val i = lineIndex(table, ls)
        if (i < 0 || i == 1) return
        val col = columnAt(t, ls, pos, table.columns)
        val ds = table.lines[1]
        val de = lineEnd(t, ds)
        val now = MdParser.tableAlignments(t, ds, de) ?: return
        val cells = rowCells(t, ds, table.columns)
        cells[col] = when (if (now[col] == align) 0 else align) {
            1 -> ":--"
            2 -> ":-:"
            3 -> "--:"
            else -> "---"
        }
        // The cursor is on another line, and stays in its cell.
        t.replace(ds, de, rowText(cells))
    }

    /** Inserts an empty two-column table at the cursor, on lines of its own. */
    fun insertTable(v: EditorView) {
        val t = v.text
        val at = maxOf(v.selectionStart, v.selectionEnd)
        if (at < 0) return
        val ls = lineStart(t, at)
        val head = when {
            at > ls -> "\n\n"
            ls > 0 && lineStart(t, ls - 1) != ls - 1 -> "\n" // the line above has text: keep a blank line between
            else -> ""
        }
        val tail = if (at < t.length && lineEnd(t, at) > at) "\n\n" else if (at < t.length && lineEnd(t, at + 1) > at + 1) "\n" else ""
        t.insert(at, head + "|  |  |\n| --- | --- |\n|  |  |" + tail)
        v.setSelection(at + head.length + 2)
    }

    /** Wraps the selection in [marker] (or removes it when already wrapped). */
    fun toggleInline(v: EditorView, marker: String) {
        val t = v.text
        val a = minOf(v.selectionStart, v.selectionEnd)
        val b = maxOf(v.selectionStart, v.selectionEnd)
        if (a < 0) return
        val m = marker.length
        if (a == b) {
            if (regionIs(t, a - m, marker) && regionIs(t, b, marker)) {
                // Empty pair around the cursor: toggle it off again.
                t.delete(a - m, b + m)
            } else if (regionIs(t, b, marker)) {
                // Cursor right before a closing marker: step over it instead of nesting a new pair.
                v.setSelection(b + m)
            } else {
                t.insert(a, marker + marker)
                v.setSelection(a + m)
            }
            return
        }
        // A single "*" only counts as italic when the run of stars is odd ("**x**" is just bold).
        val star = marker == "*"
        val outside = if (star) runBefore(t, a, '*') % 2 == 1 && runAfter(t, b, '*') % 2 == 1
        else regionIs(t, a - m, marker) && regionIs(t, b, marker)
        val inside = b - a >= 2 * m && (
            if (star) runAfter(t, a, '*') % 2 == 1 && runBefore(t, b, '*') % 2 == 1
            else regionIs(t, a, marker) && regionIs(t, b - m, marker)
            )
        v.undo.beginBatch()
        try {
            if (outside) {
                t.delete(b, b + m)
                t.delete(a - m, a)
                v.setSelection(a - m, b - m)
            } else if (inside) {
                t.delete(b - m, b)
                t.delete(a, a + m)
                v.setSelection(a, b - 2 * m)
            } else {
                t.insert(b, marker)
                t.insert(a, marker)
                v.setSelection(a + m, b + m)
            }
        } finally {
            v.undo.endBatch()
        }
    }

    private fun runBefore(t: CharSequence, pos: Int, ch: Char): Int {
        var n = 0
        while (pos - n - 1 >= 0 && t[pos - n - 1] == ch) n++
        return n
    }

    private fun runAfter(t: CharSequence, pos: Int, ch: Char): Int {
        var n = 0
        while (pos + n < t.length && t[pos + n] == ch) n++
        return n
    }

    private fun regionIs(t: CharSequence, at: Int, s: String): Boolean {
        if (at < 0 || at + s.length > t.length) return false
        for (i in s.indices) if (t[at + i] != s[i]) return false
        return true
    }

    fun insertLink(v: EditorView) {
        val t = v.text
        val a = minOf(v.selectionStart, v.selectionEnd)
        val b = maxOf(v.selectionStart, v.selectionEnd)
        if (a < 0) return
        v.undo.beginBatch()
        try {
            if (a == b) {
                t.insert(a, "[]()")
                v.setSelection(a + 1)
            } else {
                val sel = TextUtils.substring(t, a, b)
                if (sel.startsWith("http://") || sel.startsWith("https://")) {
                    t.replace(a, b, "[]($sel)")
                    v.setSelection(a + 1)
                } else {
                    t.insert(b, "]()")
                    t.insert(a, "[")
                    v.setSelection(b + 3)
                }
            }
        } finally {
            v.undo.endBatch()
        }
    }

    fun insertCodeBlock(v: EditorView) {
        val t = v.text
        val a = minOf(v.selectionStart, v.selectionEnd)
        val b = maxOf(v.selectionStart, v.selectionEnd)
        if (a < 0) return
        val head = (if (a > 0 && t[a - 1] != '\n') "\n" else "") + "```\n"
        val tail = "\n```" + (if (b < t.length && t[b] != '\n') "\n" else "")
        v.undo.beginBatch()
        try {
            t.insert(b, tail)
            t.insert(a, head)
        } finally {
            v.undo.endBatch()
        }
        if (a == b) v.setSelection(a + head.length) else v.setSelection(a + head.length, b + head.length)
    }

    /** Sets (level 1..6) or removes (level 0) the heading marker of every selected line. */
    fun setHeading(v: EditorView, level: Int) {
        forEachSelectedLine(v) { t, ls, line, _ ->
            val m = HEADING_RE.find(line)
            val newPrefix = if (level > 0) "#".repeat(level) + " " else ""
            if (m != null) t.replace(ls + m.groupValues[1].length, ls + m.value.length, newPrefix)
            else if (newPrefix.isNotEmpty() && (line.isNotBlank() || !multiLine(v))) t.insert(ls, newPrefix)
        }
    }

    fun toggleBullet(v: EditorView) {
        forEachSelectedLine(v) { t, ls, line, _ ->
            val ul = UL_RE.find(line)
            val ol = OL_RE.find(line)
            val task = TASK_RE.find(line)
            if (task != null && ul != null) {
                t.delete(ls + ul.groupValues[1].length, ls + task.value.length)
            } else if (ul != null) {
                t.delete(ls + ul.groupValues[1].length, ls + ul.value.length)
            } else if (ol != null) {
                t.replace(ls + ol.groupValues[1].length, ls + ol.value.length, "- ")
            } else if (line.isNotBlank() || !multiLine(v)) {
                t.insert(ls + indentLength(line), "- ")
            }
        }
    }

    fun toggleOrdered(v: EditorView) {
        forEachSelectedLine(v) { t, ls, line, index ->
            val ul = UL_RE.find(line)
            val ol = OL_RE.find(line)
            if (ol != null) {
                t.delete(ls + ol.groupValues[1].length, ls + ol.value.length)
            } else if (ul != null) {
                t.replace(ls + ul.groupValues[1].length, ls + ul.value.length, "${index + 1}. ")
            } else if (line.isNotBlank() || !multiLine(v)) {
                t.insert(ls + indentLength(line), "${index + 1}. ")
            }
        }
    }

    /** No list -> "- [ ] ", bullet -> task, unchecked <-> checked. */
    fun toggleTask(v: EditorView) {
        forEachSelectedLine(v) { t, ls, line, _ ->
            val task = TASK_RE.find(line)
            val ul = UL_RE.find(line)
            val ol = OL_RE.find(line)
            if (task != null) {
                val box = ls + line.indexOf('[', task.groupValues[1].length)
                t.replace(box + 1, box + 2, if (task.groupValues[3] == " ") "x" else " ")
            } else if (ul != null) {
                t.insert(ls + ul.value.length, "[ ] ")
            } else if (ol != null) {
                t.insert(ls + ol.value.length, "[ ] ")
            } else if (line.isNotBlank() || !multiLine(v)) {
                t.insert(ls + indentLength(line), "- [ ] ")
            }
        }
    }

    fun toggleQuote(v: EditorView) {
        forEachSelectedLine(v) { t, ls, line, _ ->
            if (line.startsWith("> ")) t.delete(ls, ls + 2)
            else if (line.startsWith(">")) t.delete(ls, ls + 1)
            else t.insert(ls, "> ")
        }
    }

    /** Indents (or outdents) every selected line by one tab. */
    fun indent(v: EditorView, increase: Boolean) {
        forEachSelectedLine(v) { t, ls, line, _ ->
            if (increase) {
                if (line.isNotEmpty() || !multiLine(v)) t.insert(ls, "\t")
            } else if (line.startsWith("\t")) {
                t.delete(ls, ls + 1)
            } else {
                var n = 0
                while (n < 4 && n < line.length && line[n] == ' ') n++
                if (n > 0) t.delete(ls, ls + n)
            }
        }
    }

    private fun multiLine(v: EditorView): Boolean {
        val t = v.text
        val a = minOf(v.selectionStart, v.selectionEnd).coerceAtLeast(0)
        val b = maxOf(v.selectionStart, v.selectionEnd).coerceAtLeast(0)
        return TextUtils.indexOf(t, '\n', a, b) >= 0
    }

    private fun indentLength(line: String): Int {
        var n = 0
        while (n < line.length && (line[n] == ' ' || line[n] == '\t')) n++
        return n
    }

    /**
     * Runs [block] for each line touched by the selection, last line first so that offsets of the
     * lines still to be processed stay valid. The whole thing is one undo step.
     */
    private inline fun forEachSelectedLine(v: EditorView, block: (t: Editable, ls: Int, line: String, index: Int) -> Unit) {
        val t = v.text
        val a = minOf(v.selectionStart, v.selectionEnd)
        var b = maxOf(v.selectionStart, v.selectionEnd)
        if (a < 0) return
        // A selection ending right at the start of a line does not include that line.
        if (b > a && t[b - 1] == '\n') b--
        val starts = ArrayList<Int>()
        var ls = lineStart(t, a)
        while (true) {
            starts.add(ls)
            val le = lineEnd(t, ls)
            if (le >= b || le >= t.length) break
            ls = le + 1
        }
        v.undo.beginBatch()
        try {
            for (i in starts.indices.reversed()) {
                val s = starts[i]
                block(t, s, TextUtils.substring(t, s, lineEnd(t, s)), i)
            }
        } finally {
            v.undo.endBatch()
        }
    }
}
