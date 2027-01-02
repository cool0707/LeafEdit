package io.github.cool0707.leafedit

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Build
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.Layout
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import io.github.cool0707.leafedit.md.MdActions
import io.github.cool0707.leafedit.md.MdParser
import io.github.cool0707.leafedit.md.MdStyler
import io.github.cool0707.leafedit.md.MdTableRow

/**
 * Holds the editor and, on top of it, the text field a table cell is edited in. The field is
 * placed over its cell after the editor has been measured, so it follows the table as columns
 * change their width.
 */
class EditorFrame @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : FrameLayout(context, attrs) {
    internal var cell: View? = null
    /** Fills in where [cell] goes (in this view's coordinates); false when there is no such place. */
    internal var cellBounds: ((Rect) -> Boolean)? = null
    internal var onCellPlaced: (() -> Unit)? = null
    private val rect = Rect()
    private var placed = false

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val c = cell
        placed = c != null && c.visibility != View.GONE && cellBounds?.invoke(rect) == true
        if (placed) {
            c!!.measure(
                MeasureSpec.makeMeasureSpec(rect.width().coerceAtLeast(1), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
            )
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val c = cell
        if (placed && c != null) {
            c.layout(rect.left, rect.top, rect.left + c.measuredWidth, rect.top + c.measuredHeight)
            onCellPlaced?.invoke()
        }
    }
}

/**
 * Edits one cell of a rendered table in place. The document stays in the [editor]; the cell's
 * source text is shown in a small text field over the cell, and every change made there is
 * written back to the document right away, so undo, saving and the toolbar keep working on the
 * one text. The cell that is edited is the one the editor's own cursor is in.
 */
internal class CellEditor(private val editor: EditorView) {
    private var field: CellText? = null
    private var edit: MdStyler.CellEdit? = null
    /** The field's text is being set from the document. */
    private var loading = false
    /** The document is being changed from the field. */
    private var committing = false
    /** A tap on the cell (editor coordinates) that still has to place the cursor in the field. */
    private var tapX = Float.NaN
    private var tapY = 0f
    private var tapColumn = -1
    private var awaitingPlacement = false

    val active: Boolean get() = edit != null

    fun hasFocus(): Boolean = field?.hasFocus() == true

    /** The view text is typed into right now: the cell's field, or the editor itself. */
    fun target(): View = if (active) field!! else editor

    private fun frame(): EditorFrame? = editor.parent as? EditorFrame

    private fun rowAt(t: Spanned, ls: Int): MdTableRow? {
        for (sp in t.getSpans(ls, ls, MdTableRow::class.java)) if (t.getSpanStart(sp) == ls) return sp
        return null
    }

    /** Start of the line of the cell being edited, or -1 when it cannot be told any more. */
    private fun editLine(): Int {
        val ce = edit ?: return -1
        val t = editor.text
        val p = t.getSpanStart(ce.mark)
        return if (p >= 0 && MdStyler.lineStart(t, p) == p) p else -1
    }

    // ---- following the editor's cursor ----

    /**
     * Opens, moves or closes the cell's field so that it matches the editor's selection: a cursor
     * (or a selection within one cell) on a rendered table row is edited in that cell.
     */
    fun sync() {
        val t = editor.text
        var a = editor.selectionStart
        var b = editor.selectionEnd
        if (!editor.markdown || editor.readOnly || editor.styler.mode != MdStyler.MODE_LIVE || a < 0 || b < 0 || frame() == null) {
            close()
            return
        }
        if (a > b) { val x = a; a = b; b = x }
        val ls = MdStyler.lineStart(t, a)
        val le = MdStyler.lineEnd(t, ls)
        val row = rowAt(t, ls)
        if (row == null || b > le) {
            close()
            return
        }
        if (row.row < 0) {
            // The rule under the header is no place for a cursor: go to the header.
            if (a == b && ls > 0) {
                val hs = MdStyler.lineStart(t, ls - 1)
                val cells = MdParser.splitTableRow(t, hs, ls - 1)
                editor.setSelection(if (cells.size >= 2) cells[1] else hs)
            } else {
                close()
            }
            return
        }
        val cells = MdParser.splitTableRow(t, ls, le)
        val n = cells.size / 2
        var col = n - 1
        for (c in 0 until n) {
            if (a <= cells[2 * c + 1]) { col = c; break }
        }
        col = col.coerceIn(0, row.table.columns - 1)
        if (a == b && a == le) {
            // A row can have fewer cells than the table has columns. The missing ones have no
            // place in the text yet, so the cursor waits at the end of the line for them.
            val cur = edit
            if (tapColumn >= n && tapColumn < row.table.columns) col = tapColumn
            else if (cur != null && cur.column >= n && cur.column < row.table.columns && editLine() == ls) col = cur.column
        }
        tapColumn = -1
        if (a != b && (col >= n || a < cells[2 * col] || b > cells[2 * col + 1])) {
            // The selection covers more than one cell: that is a selection of source text.
            close()
            return
        }
        val ce = edit
        val opened = ce == null || editLine() != ls || ce.column != col
        if (opened) open(ls, col)
        val f = field ?: return
        if (toDoc(minOf(f.selectionStart, f.selectionEnd)) != a || toDoc(maxOf(f.selectionStart, f.selectionEnd)) != b) {
            val len = f.text.length
            loading = true
            try {
                f.setSelection(fromDoc(a).coerceIn(0, len), fromDoc(b).coerceIn(0, len))
            } finally {
                loading = false
            }
        }
        if (!opened && !awaitingPlacement) applyTap()
    }

    private fun open(ls: Int, col: Int) {
        detach(true)
        val t = editor.text
        val f = field ?: createField()
        val mark = Any()
        t.setSpan(mark, ls, ls, Spanned.SPAN_MARK_MARK)
        val raw = cellSource(ls, col)
        val ce = MdStyler.CellEdit(mark, col, raw)
        edit = ce
        editor.styler.cellEdit = ce
        editor.styler.refreshTable(t, ls)
        val row = rowAt(t, ls)
        val header = row?.row == 0
        f.setTextSize(TypedValue.COMPLEX_UNIT_PX, editor.textSize)
        f.typeface = if (header) Typeface.create(editor.typeface, Typeface.BOLD) else editor.typeface
        f.setTextColor(editor.currentTextColor)
        f.setLineSpacing(0f, row?.table?.cellSpacing ?: 1f)
        f.gravity = Gravity.TOP or when (row?.table?.alignOf(col)) {
            2 -> Gravity.CENTER_HORIZONTAL
            3 -> Gravity.END
            else -> Gravity.START
        }
        loading = true
        try {
            f.setText(raw)
        } finally {
            loading = false
        }
        val wasActive = f.visibility == View.VISIBLE
        f.visibility = View.VISIBLE
        awaitingPlacement = true
        frame()?.requestLayout()
        if (editor.hasFocus()) {
            // A text field that takes the focus may move its cursor (to the end, when it has no
            // layout yet). That is not the user moving it: sync() sets it from the document next.
            loading = true
            try {
                f.requestFocus()
            } finally {
                loading = false
            }
            // The keyboard was asked for by the editor, which has just given the focus away.
            if (!tapX.isNaN() && f.showSoftInputOnFocus) {
                f.post {
                    if (f.hasFocus()) f.context.getSystemService(InputMethodManager::class.java)?.showSoftInput(f, 0)
                }
            }
        }
        if (!wasActive) editor.listener?.onTableCellEditing(true)
    }

    /** Stops editing the cell; the document already has its text. */
    fun close() {
        if (edit == null && field?.visibility != View.VISIBLE) return
        detach(true)
        val f = field ?: return
        if (f.visibility == View.VISIBLE) {
            if (f.hasFocus()) editor.requestFocus()
            f.visibility = View.GONE
            frame()?.requestLayout()
            editor.listener?.onTableCellEditing(false)
        }
    }

    /** Lets go of the cell. With [render], its table is drawn with the cell's own text again. */
    private fun detach(render: Boolean) {
        val ce = edit ?: return
        edit = null
        editor.styler.cellEdit = null
        tapX = Float.NaN
        awaitingPlacement = false
        val t = editor.text
        val p = t.getSpanStart(ce.mark)
        t.removeSpan(ce.mark)
        if (render && p >= 0) editor.styler.refreshTable(t, p)
    }

    /** The document is about to be replaced as a whole: forget the cell without touching the text. */
    fun drop() {
        val ce = edit ?: return
        edit = null
        editor.styler.cellEdit = null
        editor.text.removeSpan(ce.mark)
        tapX = Float.NaN
        awaitingPlacement = false
    }

    /** The editor's text changed. Unless the change came from the field, show what the cell holds now. */
    fun onDocumentChanged() {
        if (committing) return
        val ce = edit ?: return
        val ls = editLine()
        val t = editor.text
        if (ls < 0 || (rowAt(t, ls)?.row ?: -1) < 0) {
            close()
            return
        }
        val raw = cellSource(ls, ce.column)
        val f = field ?: return
        if (raw != f.text.toString().trim(' ', '\t')) {
            ce.text = raw
            loading = true
            try {
                f.setText(raw)
            } finally {
                loading = false
            }
            editor.styler.refreshTable(t, ls)
            frame()?.requestLayout()
        }
    }

    // ---- the cell's text ----

    private fun cellSource(ls: Int, col: Int): String {
        val t = editor.text
        val cells = MdParser.splitTableRow(t, ls, MdStyler.lineEnd(t, ls))
        return if (2 * col + 1 < cells.size) TextUtils.substring(t, cells[2 * col], cells[2 * col + 1]) else ""
    }

    private fun leadingBlanks(s: CharSequence): Int {
        var i = 0
        while (i < s.length && (s[i] == ' ' || s[i] == '\t')) i++
        return i
    }

    /** Offset in the document for an offset in the field. */
    private fun toDoc(offset: Int): Int {
        val ce = edit ?: return -1
        val ls = editLine()
        if (ls < 0) return -1
        val t = editor.text
        val le = MdStyler.lineEnd(t, ls)
        val cells = MdParser.splitTableRow(t, ls, le)
        if (2 * ce.column + 1 >= cells.size) return le
        val a = cells[2 * ce.column]
        val b = cells[2 * ce.column + 1]
        return a + (offset - leadingBlanks(field!!.text)).coerceIn(0, b - a)
    }

    private fun fromDoc(pos: Int): Int {
        val ce = edit ?: return 0
        val ls = editLine()
        if (ls < 0) return 0
        val t = editor.text
        val cells = MdParser.splitTableRow(t, ls, MdStyler.lineEnd(t, ls))
        val lead = leadingBlanks(field!!.text)
        if (2 * ce.column + 1 >= cells.size) return lead
        val a = cells[2 * ce.column]
        val b = cells[2 * ce.column + 1]
        return lead + (pos - a).coerceIn(0, b - a)
    }

    /** Writes the field's text into the document. */
    private fun commit() {
        val ce = edit ?: return
        val f = field ?: return
        val ls = editLine()
        if (ls < 0) return
        val t = editor.text
        ce.text = f.text.toString()
        val wanted = ce.text.toString().trim(' ', '\t')
        var le = MdStyler.lineEnd(t, ls)
        var cells = MdParser.splitTableRow(t, ls, le)
        committing = true
        try {
            if (2 * ce.column + 1 >= cells.size) {
                // The row has fewer cells than the table has columns: add the missing ones first.
                if (wanted.isNotEmpty()) {
                    val missing = ce.column + 1 - cells.size / 2
                    val closed = le > ls && t[le - 1] == '|'
                    editor.edit { it.insert(le, (if (closed) "" else " |") + "  |".repeat(missing)) }
                    le = MdStyler.lineEnd(t, ls)
                    cells = MdParser.splitTableRow(t, ls, le)
                }
            }
            if (2 * ce.column + 1 < cells.size) {
                val a = cells[2 * ce.column]
                val b = cells[2 * ce.column + 1]
                val old = TextUtils.substring(t, a, b)
                if (old != wanted) {
                    // Only what differs, so that undo sees typing as typing.
                    var p = 0
                    val max = minOf(old.length, wanted.length)
                    while (p < max && old[p] == wanted[p]) p++
                    var s = 0
                    while (s < max - p && old[old.length - 1 - s] == wanted[wanted.length - 1 - s]) s++
                    editor.edit { it.replace(a + p, b - s, wanted.substring(p, wanted.length - s)) }
                } else {
                    editor.styler.refreshTable(t, ls)
                }
            } else {
                editor.styler.refreshTable(t, ls)
            }
        } finally {
            committing = false
        }
        frame()?.requestLayout()
        mirrorSelection()
    }

    /** Moves the editor's selection to where the field's selection is. */
    private fun mirrorSelection() {
        val f = field ?: return
        if (edit == null) return
        val a = toDoc(minOf(f.selectionStart, f.selectionEnd))
        val b = toDoc(maxOf(f.selectionStart, f.selectionEnd))
        if (a < 0 || b < 0) return
        if (editor.selectionStart != a || editor.selectionEnd != b) editor.setSelection(a, b)
    }

    // ---- moving between cells ----

    /** Tab: the next or previous cell; after the last one, a new row. */
    private fun tab(forward: Boolean) {
        mirrorSelection()
        MdActions.tableTab(editor, forward)
        sync()
    }

    /**
     * Moves to the same column [dir] rows down (1) or up (-1). At the end of the table, Enter
     * ([create]) adds a row, or leaves the table when the current row is still empty; an arrow
     * key just leaves it. Returns false when there was nowhere to go.
     */
    private fun moveRow(dir: Int, create: Boolean): Boolean {
        val ce = edit ?: return false
        val ls = editLine()
        if (ls < 0) return false
        val t = editor.text
        val col = ce.column
        val le = MdStyler.lineEnd(t, ls)
        var target = if (dir > 0) (if (le < t.length) le + 1 else -1) else (if (ls > 0) MdStyler.lineStart(t, ls - 1) else -1)
        var last = if (dir > 0) le else ls
        var row = if (target >= 0) rowAt(t, target) else null
        if (row != null && row.row < 0) {
            // Step over the rule under the header.
            last = if (dir > 0) MdStyler.lineEnd(t, target) else target
            target = if (dir > 0) (if (last < t.length) last + 1 else -1) else (if (target > 0) MdStyler.lineStart(t, target - 1) else -1)
            row = if (target >= 0) rowAt(t, target) else null
        }
        if (row != null && row.row >= 0) {
            val cells = MdParser.splitTableRow(t, target, MdStyler.lineEnd(t, target))
            editor.setSelection(if (2 * col + 1 < cells.size) cells[2 * col + 1] else MdStyler.lineEnd(t, target))
            sync()
            return true
        }
        if (!create) {
            // Leave the table: the line above or below it, when there is one.
            val out = if (dir > 0) (if (last < t.length) last + 1 else -1) else (if (last > 0) last - 1 else -1)
            if (out < 0) return false
            editor.setSelection(if (dir > 0) MdStyler.lineEnd(t, out) else out)
            sync()
            return true
        }
        val cells = MdParser.splitTableRow(t, ls, le)
        var blank = rowAt(t, ls)?.row != 0
        for (c in 0 until cells.size / 2) if (cells[2 * c] != cells[2 * c + 1]) blank = false
        val cols = rowAt(t, ls)?.table?.columns ?: 1
        close()
        if (blank) {
            // Enter on an empty last row ends the table: the row becomes an empty line.
            editor.edit { it.delete(ls, le) }
            editor.setSelection(ls)
        } else {
            editor.edit { it.insert(last, "\n|" + "  |".repeat(cols)) }
            val ns = last + 1
            val nc = MdParser.splitTableRow(t, ns, MdStyler.lineEnd(t, ns))
            editor.setSelection(if (2 * col + 1 < nc.size) nc[2 * col] else ns)
        }
        sync()
        return true
    }

    // ---- placement ----

    /** A tap on the cell in [column] at the given editor coordinates: the cursor goes where the finger was. */
    fun tapAt(x: Float, y: Float, column: Int) {
        tapX = x
        tapY = y
        tapColumn = column
    }

    private fun applyTap() {
        val f = field ?: return
        if (tapX.isNaN() || edit == null) return
        val x = tapX + editor.left - f.left
        val y = tapY + editor.top - f.top
        tapX = Float.NaN
        if (f.layout == null) return
        val off = f.getOffsetForPosition(x.coerceIn(0f, f.width.toFloat()), y.coerceIn(0f, f.height.toFloat()))
        if (off in 0..f.text.length) f.setSelection(off)
    }

    private fun bounds(out: Rect): Boolean {
        val ce = edit ?: return false
        val ls = editLine()
        if (ls < 0) return false
        val row = rowAt(editor.text, ls) ?: return false
        val l = editor.layout ?: return false
        if (row.row < 0) return false
        val line = l.getLineForOffset(ls)
        row.table.cellBounds(row.row, ce.column, out)
        out.offset(
            editor.left + editor.totalPaddingLeft + l.getLineLeft(line).toInt(),
            editor.top + editor.totalPaddingTop + l.getLineTop(line),
        )
        return true
    }

    private fun createField(): CellText {
        val f = CellText(editor.context)
        field = f
        f.owner = this
        val fr = frame() ?: throw IllegalStateException("the editor must be inside an EditorFrame")
        fr.cell = f
        fr.cellBounds = { bounds(it) }
        fr.onCellPlaced = {
            awaitingPlacement = false
            applyTap()
        }
        f.visibility = View.GONE
        fr.addView(f, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        return f
    }

    /** The text field over the cell. */
    // WrongConstant: the break strategy constant of LineBreaker has the same value but needs API 29.
    @SuppressLint("AppCompatCustomView", "ViewConstructor", "WrongConstant")
    private class CellText(context: Context) : EditText(context) {
        var owner: CellEditor? = null

        init {
            background = null
            setPadding(0, 0, 0, 0)
            includeFontPadding = false
            minWidth = 0
            minHeight = 0
            minimumWidth = 0
            minimumHeight = 0
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            // Lines as high as in the rendered cells, whatever font a character comes from.
            if (Build.VERSION.SDK_INT >= 28) isFallbackLineSpacing = false
            breakStrategy = Layout.BREAK_STRATEGY_SIMPLE
            hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
            setHorizontallyScrolling(false)
            filters = arrayOf(
                InputFilter { source, start, end, dest, dstart, _ ->
                    val o = owner
                    if (o == null || o.loading) return@InputFilter null
                    var special = false
                    for (i in start until end) if (source[i] == '\n' || source[i] == '|') special = true
                    if (!special) return@InputFilter null
                    if (end - start == 1 && source[start] == '\n') {
                        // Enter does not break the line inside a cell: it goes on to the next row.
                        post { o.moveRow(1, true) }
                        return@InputFilter ""
                    }
                    // A cell is one line of the document, and a pipe would end it.
                    val sb = StringBuilder(end - start + 4)
                    for (i in start until end) {
                        val ch = source[i]
                        if (ch == '\n') {
                            sb.append(' ')
                        } else if (ch == '|') {
                            val prev = if (i > start) source[i - 1] else if (dstart > 0) dest[dstart - 1] else ' '
                            if (prev != '\\') sb.append('\\')
                            sb.append('|')
                        } else {
                            sb.append(ch)
                        }
                    }
                    sb.toString()
                },
            )
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable) {
                    val o = owner
                    if (o != null && !o.loading) o.commit()
                }
            })
        }

        override fun onSelectionChanged(selStart: Int, selEnd: Int) {
            super.onSelectionChanged(selStart, selEnd)
            val o = owner
            if (o != null && !o.loading && !o.committing) o.mirrorSelection()
        }

        override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
            val ic = super.onCreateInputConnection(outAttrs)
            outAttrs.imeOptions = outAttrs.imeOptions or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
            return ic
        }

        override fun onTextContextMenuItem(id: Int): Boolean {
            val o = owner
            when (id) {
                android.R.id.undo -> { o?.editor?.performUndo(); return true }
                android.R.id.redo -> { o?.editor?.performRedo(); return true }
                // Always paste as plain text: foreign formatting spans have no meaning in a text file.
                android.R.id.paste -> return super.onTextContextMenuItem(android.R.id.pasteAsPlainText)
            }
            return super.onTextContextMenuItem(id)
        }

        override fun onKeyShortcut(keyCode: Int, event: KeyEvent): Boolean {
            val o = owner
            if (o != null && event.isCtrlPressed && !event.isAltPressed) {
                when (keyCode) {
                    KeyEvent.KEYCODE_Z, KeyEvent.KEYCODE_Y, KeyEvent.KEYCODE_B, KeyEvent.KEYCODE_I, KeyEvent.KEYCODE_K -> {
                        // These act on the document; the cell follows.
                        o.mirrorSelection()
                        return o.editor.onKeyShortcut(keyCode, event)
                    }
                }
            }
            return super.onKeyShortcut(keyCode, event)
        }

        override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
            val o = owner
            if (o != null && !event.isCtrlPressed && !event.isAltPressed) {
                when (keyCode) {
                    KeyEvent.KEYCODE_TAB -> {
                        o.tab(!event.isShiftPressed)
                        return true
                    }
                    KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        o.moveRow(1, true)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> if (!event.isShiftPressed) {
                        val l = layout
                        val up = keyCode == KeyEvent.KEYCODE_DPAD_UP
                        val line = if (l != null) l.getLineForOffset(selectionEnd.coerceAtLeast(0)) else 0
                        val edge = l == null || (if (up) line == 0 else line == l.lineCount - 1)
                        if (edge && o.moveRow(if (up) -1 else 1, false)) return true
                    }
                }
            }
            return super.onKeyDown(keyCode, event)
        }
    }
}
