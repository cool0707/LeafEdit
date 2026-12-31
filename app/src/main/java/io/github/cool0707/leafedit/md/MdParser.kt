package io.github.cool0707.leafedit.md

/** A styled range produced by [MdParser]. Offsets are absolute offsets into the parsed text. */
class MdTok(
    @JvmField val start: Int,
    @JvmField val end: Int,
    @JvmField val kind: Int,
    @JvmField val arg: Int = 0,
    @JvmField val data: String? = null,
    @JvmField val extra: String? = null,
) {
    override fun toString(): String = "MdTok($kind,$start,$end,$arg${if (data != null) ",$data" else ""})"

    companion object {
        /** Syntax marker: hidden unless the line is revealed (cursor on it), dimmed otherwise. */
        const val MARK = 0
        /** Always visible, dimmed. */
        const val DIM = 1
        /** arg = level 1..6 */
        const val HEADING = 2
        const val BOLD = 3
        const val ITALIC = 4
        const val STRIKE = 5
        const val HIGHLIGHT = 6
        const val CODE = 7
        /** data = url */
        const val LINK = 8
        const val WIKILINK = 9
        const val TAG = 10
        /** Whole line inside a fenced block / front matter. arg = [FENCE_OPEN], [FENCE_BODY] or [FENCE_CLOSE] */
        const val CODE_LINE = 11
        /** Whole line is a block quote. arg = nesting depth */
        const val QUOTE = 12
        /** The marker character of an unordered list item. */
        const val BULLET = 13
        /** The "1." marker of an ordered list item. */
        const val ORDERED = 14
        /** The "- " in front of a task checkbox: hidden when the line is not revealed. */
        const val TASK_PREFIX = 15
        /** The "[ ]" of a task. arg = 1 when checked */
        const val CHECKBOX = 16
        /** Text of a completed task. */
        const val TASK_DONE = 17
        const val HR = 18
        /** Whole line is a table row. arg = 1 for a delimiter row ("|---|---|") */
        const val TABLE = 19
        /** [start, end) is the list prefix that wrapped lines are indented by. arg = 1 for an unordered task */
        const val HANG = 20
        /** Callout type label, e.g. the "note" of "> [!note]". */
        const val CALLOUT = 21
        const val FOOTNOTE = 22
        /** A whole image embed. data = source (path or URL), extra = alt text, arg = requested width (0: natural) */
        const val IMAGE = 23

        const val FENCE_OPEN = 0
        const val FENCE_BODY = 1
        const val FENCE_CLOSE = 2
    }
}

/** Block state carried from one line to the next. */
data class LineState(val kind: Int, val ch: Char, val len: Int) {
    companion object {
        const val K_NONE = 0
        const val K_FENCE = 1
        const val K_FRONT = 2
        @JvmField val NONE = LineState(K_NONE, ' ', 0)
        @JvmField val FRONT = LineState(K_FRONT, '-', 3)
    }
}

/**
 * Line-oriented Markdown tokenizer. It is deliberately not a full CommonMark implementation:
 * every line can be styled knowing only the [LineState] left by the previous line, which is what
 * makes cheap incremental re-styling while typing possible.
 */
object MdParser {

    fun parseLine(
        t: CharSequence, ls: Int, le: Int, state: LineState, first: Boolean, out: MutableList<MdTok>,
    ): LineState {
        if (state.kind == LineState.K_FRONT) {
            val closing = isExactly(t, ls, le, "---") || isExactly(t, ls, le, "...")
            out.add(MdTok(ls, le, MdTok.CODE_LINE, if (closing) MdTok.FENCE_CLOSE else MdTok.FENCE_BODY))
            return if (closing) LineState.NONE else state
        }
        if (state.kind == LineState.K_FENCE) {
            val closing = isClosingFence(t, ls, le, state.ch, state.len)
            out.add(MdTok(ls, le, MdTok.CODE_LINE, if (closing) MdTok.FENCE_CLOSE else MdTok.FENCE_BODY))
            return if (closing) LineState.NONE else state
        }
        if (first && isExactly(t, ls, le, "---")) {
            out.add(MdTok(ls, le, MdTok.CODE_LINE, MdTok.FENCE_OPEN))
            return LineState.FRONT
        }
        val p = skipSpaces(t, ls, le, 3)
        if (p < le && (t[p] == '`' || t[p] == '~')) {
            val ch = t[p]
            val n = runLength(t, p, le, ch)
            if (n >= 3 && (ch != '`' || indexOf(t, '`', p + n, le) < 0)) {
                out.add(MdTok(ls, le, MdTok.CODE_LINE, MdTok.FENCE_OPEN))
                return LineState(LineState.K_FENCE, ch, n)
            }
        }
        parseBlock(t, ls, le, out)
        return LineState.NONE
    }

    private fun parseBlock(t: CharSequence, ls: Int, le: Int, out: MutableList<MdTok>) {
        // Block quote prefix (possibly nested).
        var s = ls
        var depth = 0
        var p = skipSpaces(t, s, le, 3)
        while (p < le && t[p] == '>') {
            depth++
            var q = p + 1
            if (q < le && t[q] == ' ') q++
            out.add(MdTok(p, q, MdTok.MARK))
            s = q
            p = skipSpaces(t, s, le, 3)
        }
        if (depth > 0) {
            out.add(MdTok(ls, le, MdTok.QUOTE, depth))
            // Callout: > [!note] Title
            if (s + 3 < le && t[s] == '[' && t[s + 1] == '!') {
                var q = s + 2
                while (q < le && (t[q].isLetterOrDigit() || t[q] == '-' || t[q] == '_')) q++
                if (q > s + 2 && q < le && t[q] == ']') {
                    var after = q + 1
                    if (after < le && (t[after] == '+' || t[after] == '-')) after++
                    out.add(MdTok(s, s + 2, MdTok.MARK))
                    out.add(MdTok(s + 2, q, MdTok.CALLOUT))
                    out.add(MdTok(q, after, MdTok.MARK))
                    parseInline(t, after, le, out)
                    return
                }
            }
        }

        p = skipSpaces(t, s, le, 3)
        if (p >= le) return

        // ATX heading
        if (t[p] == '#') {
            val n = runLength(t, p, le, '#')
            if (n <= 6 && p + n < le && (t[p + n] == ' ' || t[p + n] == '\t')) {
                var c = p + n
                while (c < le && (t[c] == ' ' || t[c] == '\t')) c++
                out.add(MdTok(p, le, MdTok.HEADING, n))
                out.add(MdTok(p, c, MdTok.MARK))
                parseInline(t, c, le, out)
                return
            }
        }

        // Thematic break
        val c0 = t[p]
        if (c0 == '-' || c0 == '*' || c0 == '_') {
            var count = 0
            var ok = true
            var i = p
            while (i < le) {
                val ch = t[i]
                if (ch == c0) count++ else if (ch != ' ' && ch != '\t') { ok = false; break }
                i++
            }
            if (ok && count >= 3) {
                out.add(MdTok(p, le, MdTok.HR))
                return
            }
        }

        // List item
        var ind = s
        while (ind < le && (t[ind] == ' ' || t[ind] == '\t')) ind++
        if (ind < le) {
            var markerEnd = -1
            var ordered = false
            val m = t[ind]
            if (m == '-' || m == '*' || m == '+') {
                markerEnd = ind + 1
            } else if (m in '0'..'9') {
                var d = ind
                while (d < le && t[d] in '0'..'9' && d - ind < 9) d++
                if (d < le && (t[d] == '.' || t[d] == ')')) {
                    markerEnd = d + 1
                    ordered = true
                }
            }
            if (markerEnd in 1 until le && (t[markerEnd] == ' ' || t[markerEnd] == '\t')) {
                var c = markerEnd
                while (c < le && (t[c] == ' ' || t[c] == '\t')) c++
                val isTask = c + 2 < le && t[c] == '[' && t[c + 2] == ']' &&
                    (c + 3 == le || t[c + 3] == ' ' || t[c + 3] == '\t')
                if (isTask) {
                    val checked = t[c + 1] != ' '
                    if (ordered) out.add(MdTok(ind, markerEnd, MdTok.ORDERED))
                    else out.add(MdTok(ind, c, MdTok.TASK_PREFIX))
                    out.add(MdTok(c, c + 3, MdTok.CHECKBOX, if (checked) 1 else 0))
                    var c2 = c + 3
                    while (c2 < le && (t[c2] == ' ' || t[c2] == '\t')) c2++
                    out.add(MdTok(s, c2, MdTok.HANG, if (ordered) 0 else 1))
                    if (checked && c2 < le) out.add(MdTok(c2, le, MdTok.TASK_DONE))
                    parseInline(t, c2, le, out)
                } else {
                    out.add(MdTok(ind, markerEnd, if (ordered) MdTok.ORDERED else MdTok.BULLET))
                    out.add(MdTok(s, c, MdTok.HANG))
                    parseInline(t, c, le, out)
                }
                return
            }
        }

        // Table row
        if (t[p] == '|') {
            var delimiter = true
            var dashes = 0
            for (i in p until le) {
                val ch = t[i]
                if (ch == '-') dashes++
                else if (ch != '|' && ch != ':' && ch != ' ' && ch != '\t') { delimiter = false; break }
            }
            delimiter = delimiter && dashes > 0
            out.add(MdTok(s, le, MdTok.TABLE, if (delimiter) 1 else 0))
            if (delimiter) out.add(MdTok(s, le, MdTok.DIM))
            else parseInline(t, s, le, out)
            return
        }

        parseInline(t, s, le, out)
    }

    /**
     * Splits the table row on the line [ls, le) into cells. Returns start/end offset pairs of the
     * cell contents with surrounding blanks trimmed (start == end for an empty cell). A backslash
     * escapes a pipe; the leading and trailing pipes do not produce cells.
     */
    fun splitTableRow(t: CharSequence, ls: Int, le: Int): IntArray {
        var i = ls
        while (i < le && (t[i] == ' ' || t[i] == '\t')) i++
        if (i < le && t[i] == '|') i++
        var res = IntArray(8)
        var n = 0
        var cs = i
        var k = i
        while (k <= le) {
            if (k == le || t[k] == '|') {
                var a = cs
                while (a < k && (t[a] == ' ' || t[a] == '\t')) a++
                var b = k
                while (b > a && (t[b - 1] == ' ' || t[b - 1] == '\t')) b--
                if (a == b) {
                    // Nothing after the last pipe is not a cell.
                    if (k == le) break
                    // Empty cell: keep one blank on the left when there is one ("|  |").
                    a = minOf(cs + 1, k)
                    b = a
                }
                if (n + 2 > res.size) res = res.copyOf(res.size * 2)
                res[n++] = a
                res[n++] = b
                cs = k + 1
            } else if (t[k] == '\\' && k + 1 < le) {
                k++
            }
            k++
        }
        return if (n == res.size) res else res.copyOf(n)
    }

    /**
     * Column alignments from a table's delimiter row ("| :-- | --: |"), or null when the line is
     * not a valid delimiter row. Values: 0 = default, 1 = left, 2 = center, 3 = right.
     */
    fun tableAlignments(t: CharSequence, ls: Int, le: Int): IntArray? {
        val cells = splitTableRow(t, ls, le)
        val n = cells.size / 2
        if (n == 0) return null
        val out = IntArray(n)
        for (c in 0 until n) {
            var a = cells[2 * c]
            var b = cells[2 * c + 1]
            val left = a < b && t[a] == ':'
            if (left) a++
            val right = b > a && t[b - 1] == ':'
            if (right) b--
            if (a >= b) return null
            for (i in a until b) if (t[i] != '-') return null
            out[c] = if (left && right) 2 else if (right) 3 else if (left) 1 else 0
        }
        return out
    }

    private class Delim(@JvmField val ch: Char, @JvmField var pos: Int, @JvmField var count: Int)

    fun parseInline(t: CharSequence, s: Int, e: Int, out: MutableList<MdTok>) {
        var i = s
        var stack: ArrayList<Delim>? = null
        // Pending inline link: "[" already emitted, waiting for the matching "]".
        var linkClose = -1
        var linkEnd = -1
        var linkTextStart = -1
        var linkUrl = ""
        while (i < e) {
            val c = t[i]
            when (c) {
                '\\' -> {
                    if (i + 1 < e && isAsciiPunct(t[i + 1])) {
                        out.add(MdTok(i, i + 1, MdTok.MARK))
                        i += 2
                    } else i++
                }
                '`' -> {
                    val n = runLength(t, i, e, '`')
                    val close = findBacktickClose(t, i + n, e, n)
                    if (close >= 0) {
                        out.add(MdTok(i, i + n, MdTok.MARK))
                        if (close > i + n) out.add(MdTok(i + n, close, MdTok.CODE))
                        out.add(MdTok(close, close + n, MdTok.MARK))
                        i = close + n
                    } else i += n
                }
                '!', '[' -> {
                    val image = c == '!'
                    val b = if (image) i + 1 else i
                    if (b >= e || t[b] != '[') {
                        i++
                    } else if (b + 1 < e && t[b + 1] == '[') {
                        // [[wiki link]] / [[target|alias]]
                        val ce = findWikiClose(t, b + 2, e)
                        if (ce > b + 2) {
                            val pipe = indexOf(t, '|', b + 2, ce)
                            if (image) {
                                // ![[picture.png]] / ![[picture.png|300]]: an embedded image
                                val target = t.subSequence(b + 2, if (pipe >= 0) pipe else ce).toString().trim()
                                if (isImageName(target)) {
                                    val opt = if (pipe >= 0) t.subSequence(pipe + 1, ce).toString().trim() else ""
                                    val w = sizeOption(opt)
                                    out.add(MdTok(i, ce + 2, MdTok.IMAGE, w, target, if (w > 0) "" else opt))
                                    i = ce + 2
                                    continue
                                }
                            }
                            if (pipe >= 0 && pipe + 1 < ce) {
                                out.add(MdTok(b, pipe + 1, MdTok.MARK))
                                out.add(MdTok(pipe + 1, ce, MdTok.WIKILINK))
                            } else {
                                out.add(MdTok(b, b + 2, MdTok.MARK))
                                out.add(MdTok(b + 2, ce, MdTok.WIKILINK))
                            }
                            out.add(MdTok(ce, ce + 2, MdTok.MARK))
                            i = ce + 2
                        } else i = b + 1
                    } else if (!image && b + 1 < e && t[b + 1] == '^') {
                        val close = indexOf(t, ']', b + 2, e)
                        if (close > b + 2 && indexOf(t, ' ', b + 2, close) < 0) {
                            out.add(MdTok(b, close + 1, MdTok.FOOTNOTE))
                            i = close + 1
                        } else i++
                    } else if (image || linkClose < 0) {
                        val close = findBracketClose(t, b + 1, e)
                        val pe = if (close >= 0 && close + 1 < e && t[close + 1] == '(') {
                            findParenClose(t, close + 2, e)
                        } else -1
                        if (pe >= 0) {
                            val url = cleanUrl(t.subSequence(close + 2, pe).toString())
                            if (image && url.isNotEmpty()) {
                                // ![alt](source) / ![alt|300](source). Also allowed as the text of a link.
                                var alt = t.subSequence(b + 1, close).toString()
                                var w = 0
                                val bar = alt.lastIndexOf('|')
                                if (bar >= 0) {
                                    w = sizeOption(alt.substring(bar + 1).trim())
                                    if (w > 0) alt = alt.substring(0, bar)
                                }
                                out.add(MdTok(i, pe + 1, MdTok.IMAGE, w, url, alt.trim()))
                                i = pe + 1
                            } else if (image) {
                                // No source: nothing to show.
                                out.add(MdTok(i, pe + 1, MdTok.DIM))
                                i = pe + 1
                            } else {
                                out.add(MdTok(i, b + 1, MdTok.MARK))
                                linkTextStart = b + 1
                                linkClose = close
                                linkEnd = pe + 1
                                linkUrl = url
                                i = b + 1
                            }
                        } else i = b + 1
                    } else i = b + 1
                }
                ']' -> {
                    if (i == linkClose) {
                        if (i > linkTextStart) out.add(MdTok(linkTextStart, i, MdTok.LINK, 0, linkUrl))
                        out.add(MdTok(i, linkEnd, MdTok.MARK))
                        i = linkEnd
                        linkClose = -1
                    } else i++
                }
                '<' -> {
                    val img = if (startsWith(t, i + 1, e, "img", true) && i + 4 < e && (t[i + 4] == ' ' || t[i + 4] == '\t')) {
                        indexOf(t, '>', i + 4, e)
                    } else -1
                    if (img > 0) {
                        val tag = t.subSequence(i + 4, img).toString()
                        val src = attribute(tag, "src")
                        if (!src.isNullOrEmpty()) {
                            out.add(MdTok(i, img + 1, MdTok.IMAGE, sizeOption(attribute(tag, "width") ?: ""), src, attribute(tag, "alt") ?: ""))
                            i = img + 1
                            continue
                        }
                    }
                    var gt = -1
                    var j = i + 1
                    while (j < e) {
                        val ch = t[j]
                        if (ch == '>') { gt = j; break }
                        if (ch == ' ' || ch == '\t' || ch == '<') break
                        j++
                    }
                    if (gt > i + 1 && isAutolink(t, i + 1, gt)) {
                        val body = t.subSequence(i + 1, gt).toString()
                        val url = if (body.indexOf(':') < 0) "mailto:$body" else body
                        out.add(MdTok(i, i + 1, MdTok.MARK))
                        out.add(MdTok(i + 1, gt, MdTok.LINK, 0, url))
                        out.add(MdTok(gt, gt + 1, MdTok.MARK))
                        i = gt + 1
                    } else i++
                }
                'h' -> {
                    val end = if (i == s || !isAsciiAlnum(t[i - 1])) bareUrlEnd(t, i, e) else -1
                    if (end > 0) {
                        out.add(MdTok(i, end, MdTok.LINK, 0, t.subSequence(i, end).toString()))
                        i = end
                    } else i++
                }
                '#' -> {
                    var end = -1
                    if (i == s || t[i - 1].isWhitespace()) {
                        var j = i + 1
                        var nonDigit = false
                        while (j < e) {
                            val ch = t[j]
                            if (ch.isLetterOrDigit() || ch == '_' || ch == '-' || ch == '/') {
                                if (ch !in '0'..'9') nonDigit = true
                                j++
                            } else break
                        }
                        if (j > i + 1 && nonDigit) end = j
                    }
                    if (end > 0) {
                        out.add(MdTok(i, end, MdTok.TAG))
                        i = end
                    } else i++
                }
                '*', '_', '~', '=' -> {
                    val n = runLength(t, i, e, c)
                    if ((c == '~' || c == '=') && n != 2) {
                        i += n
                    } else {
                        val before = if (i > s) t[i - 1] else ' '
                        val after = if (i + n < e) t[i + n] else ' '
                        val wsB = before.isWhitespace()
                        val wsA = after.isWhitespace()
                        val pB = isAsciiPunct(before)
                        val pA = isAsciiPunct(after)
                        val left = !wsA && (!pA || wsB || pB)
                        val right = !wsB && (!pB || wsA || pA)
                        val canOpen = if (c == '_') left && (!right || pB) else left
                        val canClose = if (c == '_') right && (!left || pA) else right
                        var pos = i
                        var cnt = n
                        val st = stack
                        if (canClose && st != null) {
                            var k = st.size - 1
                            while (cnt > 0 && k >= 0) {
                                val o = st[k]
                                if (o.ch != c) { k--; continue }
                                val use = if (c == '*' || c == '_') (if (o.count >= 2 && cnt >= 2) 2 else 1) else 2
                                val oEnd = o.pos + o.count
                                out.add(MdTok(oEnd - use, oEnd, MdTok.MARK))
                                out.add(MdTok(pos, pos + use, MdTok.MARK))
                                val kind = when {
                                    c == '~' -> MdTok.STRIKE
                                    c == '=' -> MdTok.HIGHLIGHT
                                    use == 2 -> MdTok.BOLD
                                    else -> MdTok.ITALIC
                                }
                                out.add(MdTok(oEnd, pos, kind))
                                while (st.size > k + 1) st.removeAt(st.size - 1)
                                o.count -= use
                                cnt -= use
                                pos += use
                                if (o.count == 0) {
                                    st.removeAt(k)
                                    k--
                                }
                            }
                        }
                        if (cnt > 0 && canOpen) {
                            var st2 = stack
                            if (st2 == null) {
                                st2 = ArrayList()
                                stack = st2
                            }
                            st2.add(Delim(c, pos, cnt))
                        }
                        i += n
                    }
                }
                else -> i++
            }
        }
    }

    // ---- helpers ----

    private fun skipSpaces(t: CharSequence, from: Int, e: Int, max: Int): Int {
        var p = from
        while (p < e && p - from < max && t[p] == ' ') p++
        return p
    }

    private fun runLength(t: CharSequence, from: Int, e: Int, ch: Char): Int {
        var p = from
        while (p < e && t[p] == ch) p++
        return p - from
    }

    private fun indexOf(t: CharSequence, ch: Char, from: Int, e: Int): Int {
        for (i in from until e) if (t[i] == ch) return i
        return -1
    }

    /** True when the line, ignoring trailing blanks, is exactly [s]. */
    private fun isExactly(t: CharSequence, ls: Int, le: Int, s: String): Boolean {
        var e = le
        while (e > ls && (t[e - 1] == ' ' || t[e - 1] == '\t')) e--
        if (e - ls != s.length) return false
        for (i in s.indices) if (t[ls + i] != s[i]) return false
        return true
    }

    private fun isClosingFence(t: CharSequence, ls: Int, le: Int, ch: Char, len: Int): Boolean {
        val p = skipSpaces(t, ls, le, 3)
        val n = runLength(t, p, le, ch)
        if (n < len) return false
        for (i in p + n until le) if (t[i] != ' ' && t[i] != '\t') return false
        return true
    }

    private fun findBacktickClose(t: CharSequence, from: Int, e: Int, n: Int): Int {
        var i = from
        while (i < e) {
            if (t[i] == '`') {
                val r = runLength(t, i, e, '`')
                if (r == n) return i
                i += r
            } else i++
        }
        return -1
    }

    private fun findWikiClose(t: CharSequence, from: Int, e: Int): Int {
        var i = from
        while (i + 1 < e) {
            val ch = t[i]
            if (ch == ']' && t[i + 1] == ']') return i
            if (ch == '[' || ch == ']') return -1
            i++
        }
        return -1
    }

    private fun findBracketClose(t: CharSequence, from: Int, e: Int): Int {
        var depth = 1
        var i = from
        while (i < e) {
            when (t[i]) {
                '\\' -> i++
                '[' -> depth++
                ']' -> if (--depth == 0) return i
            }
            i++
        }
        return -1
    }

    private fun findParenClose(t: CharSequence, from: Int, e: Int): Int {
        var depth = 1
        var i = from
        while (i < e) {
            when (t[i]) {
                '\\' -> i++
                '(' -> depth++
                ')' -> if (--depth == 0) return i
            }
            i++
        }
        return -1
    }

    /** Strips an optional title and angle brackets from a link destination. */
    private fun cleanUrl(raw: String): String {
        var u = raw.trim()
        if (u.startsWith("<")) {
            val gt = u.indexOf('>')
            if (gt > 0) return u.substring(1, gt)
        }
        val sp = u.indexOfFirst { it == ' ' || it == '\t' }
        if (sp > 0) u = u.substring(0, sp)
        return u
    }

    private fun isAutolink(t: CharSequence, from: Int, e: Int): Boolean {
        // scheme:... or user@host
        var i = from
        if (t[i].isLetter() && t[i] < '\u0080') {
            i++
            while (i < e && (t[i] in 'a'..'z' || t[i] in 'A'..'Z' || t[i] in '0'..'9' || t[i] == '+' || t[i] == '.' || t[i] == '-')) i++
            if (i - from >= 2 && i < e && t[i] == ':') return true
        }
        val at = indexOf(t, '@', from, e)
        return at > from && at < e - 1 && indexOf(t, '.', at, e) > at
    }

    private fun bareUrlEnd(t: CharSequence, i: Int, e: Int): Int {
        val schemeLen = when {
            startsWith(t, i, e, "https://") -> 8
            startsWith(t, i, e, "http://") -> 7
            else -> return -1
        }
        var end = i + schemeLen
        // Only printable ASCII: a URL glued to CJK text ("…はhttps://example.com/です") stops where it should.
        while (end < e) {
            val ch = t[end]
            if (ch <= ' ' || ch > '~' || ch == '<' || ch == '>' || ch == '"' || ch == '`') break
            end++
        }
        while (end > i + schemeLen) {
            val ch = t[end - 1]
            if (ch == ')') {
                var open = 0
                var close = 0
                for (k in i until end) {
                    if (t[k] == '(') open++ else if (t[k] == ')') close++
                }
                if (close > open) end-- else break
            } else if (ch == '.' || ch == ',' || ch == ';' || ch == ':' || ch == '!' || ch == '?' ||
                ch == '\'' || ch == '*' || ch == '_' || ch == '~' || ch == ']'
            ) end-- else break
        }
        return if (end > i + schemeLen) end else -1
    }

    private fun startsWith(t: CharSequence, i: Int, e: Int, s: String, ignoreCase: Boolean = false): Boolean {
        if (i + s.length > e) return false
        for (k in s.indices) if (!t[i + k].equals(s[k], ignoreCase)) return false
        return true
    }

    private val IMAGE_TYPES = arrayOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif", "avif", "svg")

    /** Whether an embed target ("![[name]]") names a picture rather than a note. */
    private fun isImageName(name: String): Boolean {
        val dot = name.lastIndexOf('.')
        if (dot <= 0) return false
        val ext = name.substring(dot + 1).lowercase()
        return IMAGE_TYPES.any { it == ext }
    }

    /** The width of a size option ("300", "300x200", "300px"), or 0 when [s] is not one. */
    private fun sizeOption(s: String): Int {
        var n = 0
        var i = 0
        while (i < s.length && s[i] in '0'..'9' && i < 5) n = n * 10 + (s[i++] - '0')
        if (i == 0) return 0
        var rest = s.substring(i)
        if (rest == "px" || rest.isEmpty()) return n
        if (rest[0] != 'x' && rest[0] != 'X') return 0
        rest = rest.substring(1)
        return if (rest.isNotEmpty() && rest.all { it in '0'..'9' }) n else 0
    }

    /** Value of the attribute [name] in the inside of an HTML tag, or null. */
    private fun attribute(tag: String, name: String): String? {
        var from = 0
        while (true) {
            val k = tag.indexOf(name, from, ignoreCase = true)
            if (k < 0) return null
            from = k + name.length
            if (k > 0 && !tag[k - 1].isWhitespace() && tag[k - 1] != '"' && tag[k - 1] != '\'') continue
            var j = from
            while (j < tag.length && tag[j].isWhitespace()) j++
            if (j >= tag.length || tag[j] != '=') continue
            j++
            while (j < tag.length && tag[j].isWhitespace()) j++
            if (j >= tag.length) return ""
            val q = tag[j]
            if (q == '"' || q == '\'') {
                val end = tag.indexOf(q, j + 1)
                return if (end < 0) tag.substring(j + 1) else tag.substring(j + 1, end)
            }
            var end = j
            while (end < tag.length && !tag[end].isWhitespace() && tag[end] != '/') end++
            return tag.substring(j, end)
        }
    }

    private fun isAsciiAlnum(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9'

    /** Only ASCII punctuation counts for emphasis flanking, so that "**「太字」**です" works as expected. */
    fun isAsciiPunct(c: Char): Boolean =
        (c in '!'..'/') || (c in ':'..'@') || (c in '['..'`') || (c in '{'..'~')
}
