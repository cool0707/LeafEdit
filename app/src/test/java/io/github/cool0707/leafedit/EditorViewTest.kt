package io.github.cool0707.leafedit

import android.app.Activity
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import android.widget.FrameLayout
import android.widget.EditText
import android.view.View
import android.view.MotionEvent
import android.os.SystemClock
import android.graphics.Rect
import android.os.Looper
import android.text.Spanned
import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import io.github.cool0707.leafedit.md.MdActions
import io.github.cool0707.leafedit.md.MdCheckbox
import io.github.cool0707.leafedit.md.MdHidden
import io.github.cool0707.leafedit.md.MdReveal
import io.github.cool0707.leafedit.md.MdSpan
import io.github.cool0707.leafedit.md.MdStyler
import io.github.cool0707.leafedit.md.MdTableRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class EditorViewTest {
    private lateinit var v: EditorView
    private lateinit var frame: EditorFrame
    private val cellStates = ArrayList<Boolean>()
    private var edits = 0
    private val imageActions = ArrayList<Int>()

    @Before fun setUp() {
        // Attached to a window, as in the app: posted work (reveal updates, full re-styling) needs it.
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        v = EditorView(activity)
        frame = EditorFrame(activity)
        frame.addView(v, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        activity.setContentView(frame)
        v.listener = object : EditorView.Listener {
            override fun onTextEdited() { edits++ }
            override fun onOpenLink(url: String) = Unit
            override fun onZoom(deltaSp: Int) = Unit
            override fun onImagesReflow() = Unit
            override fun onImageAction(state: Int) { imageActions.add(state) }
            override fun onTableCellEditing(active: Boolean) { cellStates.add(active) }
        }
        var now = 0L
        v.undo.clock = { now += 5000; now } // every edit is its own undo step unless stated otherwise
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun type(s: String) {
        val a = v.selectionStart
        v.text.replace(a, v.selectionEnd, s)
    }

    @Test fun plainTextUndoRedo() {
        v.setDocument("hello", false, 5)
        type(" world")
        type("!")
        assertEquals("hello world!", v.text.toString())
        assertEquals(2, edits)
        assertTrue(v.performUndo())
        assertEquals("hello world", v.text.toString())
        assertTrue(v.performUndo())
        assertEquals("hello", v.text.toString())
        assertFalse(v.performUndo())
        assertTrue(v.performRedo())
        assertTrue(v.performRedo())
        assertEquals("hello world!", v.text.toString())
        assertEquals(12, v.selectionStart)
    }

    @Test fun typingMergesIntoOneUndoStep() {
        v.setDocument("", false)
        var now = 0L
        v.undo.clock = { now += 100; now }
        for (c in "abc") type(c.toString())
        // IME style re-composition: replace what was just typed
        v.text.replace(0, 3, "あいう")
        assertEquals("あいう", v.text.toString())
        assertTrue(v.performUndo())
        assertEquals("", v.text.toString())
        assertFalse(v.undo.canUndo)
    }

    @Test fun settingADocumentIsNotAnEdit() {
        v.setDocument("# a\n- b\n", true)
        idle()
        assertEquals(0, edits)
        assertFalse(v.undo.canUndo)
    }

    @Test fun listContinuesOnEnter() {
        v.setDocument("- one", true, 5)
        type("\n")
        assertEquals("- one\n- ", v.text.toString())
        assertEquals(8, v.selectionStart)
        type("two")
        type("\n")
        assertEquals("- one\n- two\n- ", v.text.toString())
        // Enter on the empty item ends the list
        type("\n")
        assertEquals("- one\n- two\n", v.text.toString())
        // ... and the automatic follow-up edit is undone together with the Enter
        assertTrue(v.performUndo())
        assertEquals("- one\n- two\n- ", v.text.toString())
    }

    @Test fun orderedAndTaskListsContinue() {
        v.setDocument("9. nine", true, 7)
        type("\n")
        assertEquals("9. nine\n10. ", v.text.toString())
        v.setDocument("  - [x] done", true, 12)
        type("\n")
        assertEquals("  - [x] done\n  - [ ] ", v.text.toString())
        v.setDocument("> quoted", true, 8)
        type("\n")
        assertEquals("> quoted\n> ", v.text.toString())
    }

    @Test fun enterInPlainTextDoesNothingSpecial() {
        v.setDocument("- one", false, 5)
        type("\n")
        assertEquals("- one\n", v.text.toString())
    }

    @Test fun revealFollowsTheCursor() {
        v.setDocument("# Title\n**bold** text\n", true, 0)
        idle()
        fun revealed() = v.text.getSpans(0, v.length(), MdReveal::class.java).map { v.text.getSpanStart(it) }
        assertEquals(listOf(0), revealed())
        v.setSelection(12)
        idle()
        assertEquals(listOf(8), revealed())
        // "# " of the heading is now hidden, the "**" of the cursor line are not
        assertEquals(listOf(0), v.text.getSpans(0, v.length(), MdHidden::class.java).map { v.text.getSpanStart(it) })
    }

    @Test fun readingModeBlocksEditsButCheckboxesToggle() {
        v.setDocument("- [ ] task\n", true)
        v.setViewMode(MdStyler.MODE_READING)
        idle()
        assertTrue(v.readOnly)
        v.text.insert(0, "x")
        v.text.delete(0, 3)
        assertEquals("- [ ] task\n", v.text.toString())
        assertEquals(0, edits)
        assertEquals(0, v.text.getSpans(0, v.length(), MdReveal::class.java).size)
        val box = v.text.getSpans(0, v.length(), MdCheckbox::class.java).single()
        assertFalse(box.checked)
        v.edit { it.replace(3, 4, "x") }
        assertEquals("- [x] task\n", v.text.toString())
        assertTrue(v.text.getSpans(0, v.length(), MdCheckbox::class.java).single().checked)
        assertEquals(1, edits)
        v.setViewMode(MdStyler.MODE_LIVE)
        idle()
        assertFalse(v.readOnly)
        assertEquals(1, v.text.getSpans(0, v.length(), MdReveal::class.java).size)
    }

    @Test fun formattingCommands() {
        v.setDocument("word", true, 0, 4)
        MdActions.toggleInline(v, "**")
        assertEquals("**word**", v.text.toString())
        assertEquals(2 to 6, v.selectionStart to v.selectionEnd)
        MdActions.toggleInline(v, "*")
        assertEquals("***word***", v.text.toString())
        MdActions.toggleInline(v, "*")
        assertEquals("**word**", v.text.toString())
        MdActions.toggleInline(v, "**")
        assertEquals("word", v.text.toString())
        assertTrue(v.performUndo())
        assertEquals("**word**", v.text.toString())

        v.setDocument("a\nb\nc", true, 0, 5)
        MdActions.toggleBullet(v)
        assertEquals("- a\n- b\n- c", v.text.toString())
        MdActions.toggleTask(v)
        assertEquals("- [ ] a\n- [ ] b\n- [ ] c", v.text.toString())
        MdActions.toggleTask(v)
        assertEquals("- [x] a\n- [x] b\n- [x] c", v.text.toString())
        MdActions.toggleBullet(v)
        assertEquals("a\nb\nc", v.text.toString())
        MdActions.toggleOrdered(v)
        assertEquals("1. a\n2. b\n3. c", v.text.toString())
        MdActions.indent(v, true)
        assertEquals("\t1. a\n\t2. b\n\t3. c", v.text.toString())
        MdActions.indent(v, false)
        MdActions.toggleOrdered(v)
        MdActions.toggleQuote(v)
        assertEquals("> a\n> b\n> c", v.text.toString())
        MdActions.toggleQuote(v)
        MdActions.setHeading(v, 2)
        assertEquals("## a\n## b\n## c", v.text.toString())
        MdActions.setHeading(v, 3)
        assertEquals("### a\n### b\n### c", v.text.toString())
        MdActions.setHeading(v, 0)
        assertEquals("a\nb\nc", v.text.toString())

        v.setDocument("", true)
        MdActions.insertLink(v)
        assertEquals("[]()", v.text.toString())
        assertEquals(1, v.selectionStart)
        v.setDocument("x", true, 1)
        MdActions.insertCodeBlock(v)
        assertEquals("x\n```\n\n```", v.text.toString())
        assertEquals(6, v.selectionStart)
    }

    @Test fun tabIndentsListItemsAndSelections() {
        v.setDocument("- a", true, 3)
        v.onKeyDown(KeyEvent.KEYCODE_TAB, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB))
        assertEquals("\t- a", v.text.toString())
        v.onKeyDown(KeyEvent.KEYCODE_TAB, KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB, 0, KeyEvent.META_SHIFT_ON))
        assertEquals("- a", v.text.toString())
    }

    @Test fun bigPasteAndFenceCascadeKeepStylingConsistent() {
        v.setDocument("start\n", true, 6)
        val big = (1..900).joinToString("\n") { "- item **$it**" }
        type(big)
        idle()
        val reference = EditorView(ApplicationProvider.getApplicationContext())
        reference.setDocument(v.text.toString(), true, v.selectionStart)
        fun dump(e: EditorView): List<String> {
            val t: Spanned = e.text
            return t.getSpans(0, t.length, MdSpan::class.java).map { "${it.javaClass.simpleName}[${t.getSpanStart(it)},${t.getSpanEnd(it)}]" }.sorted()
        }
        assertEquals(dump(reference), dump(v))
        // Opening a fence at the top turns everything below into code
        v.setSelection(0)
        type("```\n")
        idle()
        reference.setDocument(v.text.toString(), true, v.selectionStart)
        assertEquals(dump(reference), dump(v))
        assertTrue(v.performUndo())
        idle()
        reference.setDocument(v.text.toString(), true, v.selectionStart)
        assertEquals(dump(reference), dump(v))
    }

    @Test fun tabStopsSurviveReplacingEverything() {
        v.setDocument("a\tb", false)
        val before = v.text.getSpans(0, v.length(), android.text.style.TabStopSpan::class.java).size
        assertTrue(before > 0)
        v.text.replace(0, v.length(), "x\ty\tz")
        val spans = v.text.getSpans(0, v.length(), android.text.style.TabStopSpan::class.java)
        assertEquals(before, spans.size)
        assertTrue(spans.all { v.text.getSpanStart(it) == 0 && v.text.getSpanEnd(it) == v.length() })
    }

    private fun key(code: Int, shift: Boolean = false) {
        val meta = if (shift) KeyEvent.META_SHIFT_ON else 0
        v.onKeyDown(code, KeyEvent(0, 0, KeyEvent.ACTION_DOWN, code, 0, meta))
    }

    @Test fun enterCompletesAndContinuesTables() {
        v.setDocument("| a | b |", true, 9)
        type("\n")
        // A lone header row becomes a table; the cursor lands in the first cell of the new row.
        assertEquals("| a | b |\n| --- | --- |\n|  |  |", v.text.toString())
        assertEquals(26, v.selectionStart)
        type("1")
        v.setSelection(v.text.length)
        type("\n")
        assertEquals("| a | b |\n| --- | --- |\n| 1 |  |\n|  |  |", v.text.toString())
        // Enter on the empty last row ends the table.
        v.setSelection(v.text.length)
        type("\n")
        assertEquals("| a | b |\n| --- | --- |\n| 1 |  |\n", v.text.toString())
        // The automatic part is one undo step together with the line break.
        v.setDocument("| a | b |", true, 9)
        type("\n")
        assertTrue(v.performUndo())
        assertEquals("| a | b |", v.text.toString())
    }

    @Test fun enterLeavesOtherPipeLinesAlone() {
        v.setDocument("|x|", true, 3)
        type("\n")
        assertEquals("|x|\n", v.text.toString())
        v.setDocument("```\n| a | b |\n```", true, 13)
        type("\n")
        assertEquals("```\n| a | b |\n\n```", v.text.toString())
        // Enter at the end of the header of an existing table must not add a second delimiter row.
        v.setDocument("| a | b |\n|---|---|", true, 9)
        type("\n")
        assertEquals("| a | b |\n\n|---|---|", v.text.toString())
    }

    @Test fun tabMovesBetweenTableCells() {
        val src = "| a | bb |\n|---|---|\n| c | d |"
        v.setDocument(src, true, 3)
        key(KeyEvent.KEYCODE_TAB)
        assertEquals(src.indexOf("bb") + 2, v.selectionStart)
        key(KeyEvent.KEYCODE_TAB) // skips the delimiter row
        assertEquals(src.indexOf("c") + 1, v.selectionStart)
        key(KeyEvent.KEYCODE_TAB)
        assertEquals(src.indexOf("d") + 1, v.selectionStart)
        key(KeyEvent.KEYCODE_TAB, shift = true)
        assertEquals(src.indexOf("c") + 1, v.selectionStart)
        key(KeyEvent.KEYCODE_TAB, shift = true)
        assertEquals(src.indexOf("bb") + 2, v.selectionStart)
        // Tab in the last cell adds a row.
        v.setSelection(src.length - 2)
        key(KeyEvent.KEYCODE_TAB)
        assertEquals(src + "\n|  |  |", v.text.toString())
        assertEquals(src.length + 3, v.selectionStart)
    }

    @Test fun insertTableKeepsItOnItsOwnLines() {
        v.setDocument("intro", true, 5)
        MdActions.insertTable(v)
        assertEquals("intro\n\n|  |  |\n| --- | --- |\n|  |  |", v.text.toString())
        assertEquals(9, v.selectionStart)
        v.setDocument("", true, 0)
        MdActions.insertTable(v)
        assertEquals("|  |  |\n| --- | --- |\n|  |  |", v.text.toString())
        v.setDocument("a\nb", true, 2)
        MdActions.insertTable(v)
        assertEquals("a\n\n|  |  |\n| --- | --- |\n|  |  |\n\nb", v.text.toString())
    }

    /** The text field over the table cell that is being edited, or null when no cell is. */
    private fun cell(): EditText? =
        (0 until frame.childCount).map { frame.getChildAt(it) }.firstOrNull { it !== v && it.visibility == View.VISIBLE } as EditText?

    private fun rows() = v.text.getSpans(0, v.text.length, MdTableRow::class.java).map { it.row }.sorted()

    private fun cellKey(code: Int, shift: Boolean = false) {
        val meta = if (shift) KeyEvent.META_SHIFT_ON else 0
        cell()!!.onKeyDown(code, KeyEvent(0, 0, KeyEvent.ACTION_DOWN, code, 0, meta))
        idle()
    }

    @Test fun aTableCellIsEditedInPlace() {
        val src = "| a | b |\n|---|---|\n| c | d |\n\nend"
        v.setDocument(src, true, src.length)
        idle()
        assertEquals(listOf(-1, 0, 1), rows())
        assertNull(cell())
        // Cursor into a cell: the row stays rendered, and a text field over the cell holds its text.
        v.setSelection(src.indexOf("c") + 1)
        idle()
        assertEquals(listOf(-1, 0, 1), rows())
        assertTrue(v.editingCell)
        assertEquals(listOf(true), cellStates)
        val f = cell()!!
        assertEquals("c", f.text.toString())
        assertEquals(1, f.selectionStart)
        // It sits on its cell, inside the row.
        val l = v.layout
        val line = l.getLineForOffset(src.indexOf("| c"))
        assertTrue(f.width > 0 && f.height > 0)
        assertTrue(f.top >= v.totalPaddingTop + l.getLineTop(line) && f.bottom <= v.totalPaddingTop + l.getLineBottom(line))
        // Typing there goes straight into the document, as an edit that can be undone.
        f.text.insert(1, "x")
        idle()
        assertEquals("| a | b |\n|---|---|\n| cx | d |\n\nend", v.text.toString())
        assertEquals(1, edits)
        assertEquals(src.indexOf("c") + 2, v.selectionStart)
        assertTrue(v.performUndo())
        idle()
        assertEquals(src, v.text.toString())
        assertEquals("c", cell()!!.text.toString())
        // Blanks around the text are not part of the cell.
        f.text.append(" ")
        idle()
        assertEquals(src, v.text.toString())
        f.text.append("e")
        idle()
        assertEquals("| a | b |\n|---|---|\n| c e | d |\n\nend", v.text.toString())
        // A pipe would end the cell, a line break the row: one is escaped, the other becomes a blank.
        f.setText("")
        idle()
        assertEquals("| a | b |\n|---|---|\n|  | d |\n\nend", v.text.toString())
        f.text.append("p|q\nr")
        idle()
        assertEquals("| a | b |\n|---|---|\n| p\\|q r | d |\n\nend", v.text.toString())
        // Leaving the table closes the field.
        v.setSelection(v.text.length)
        idle()
        assertNull(cell())
        assertFalse(v.editingCell)
        assertEquals(listOf(true, false), cellStates)
        assertEquals(listOf(-1, 0, 1), rows())
    }

    @Test fun formattingCommandsWorkInsideACell() {
        val src = "| a | b |\n|---|---|\n| c | d |"
        v.setDocument(src, true, src.indexOf("c"))
        idle()
        val f = cell()!!
        f.setSelection(0, 1)
        idle()
        assertEquals(src.indexOf("c"), v.selectionStart)
        assertEquals(src.indexOf("c") + 1, v.selectionEnd)
        // The command changes the document; the cell shows the result and keeps the selection.
        MdActions.toggleInline(v, "**")
        idle()
        assertEquals("| a | b |\n|---|---|\n| **c** | d |", v.text.toString())
        assertEquals("**c**", cell()!!.text.toString())
        assertEquals(2, cell()!!.selectionStart)
        assertEquals(3, cell()!!.selectionEnd)
        assertEquals(listOf(-1, 0, 1), rows())
    }

    @Test fun theCellTakesTheFocusAndKeepsTheCursor() {
        val src = "| a | b |\n|---|---|\n| cdef | g |\n\nend"
        v.setDocument(src, true, src.length)
        idle()
        assertTrue(v.requestFocus())
        assertTrue(v.hasEditFocus())
        // The cursor goes into the middle of a cell: the field takes over the focus, with its
        // cursor at the same place, and the editor's own cursor stays where it was put.
        v.setSelection(src.indexOf("cdef") + 2)
        idle()
        val f = cell()!!
        assertTrue(f.hasFocus())
        assertFalse(v.hasFocus())
        assertTrue(v.hasEditFocus())
        assertSame(f, v.editTarget())
        assertEquals(2, f.selectionStart)
        assertEquals(src.indexOf("cdef") + 2, v.selectionStart)
        // Moving on to the next cell keeps the focus in the field.
        cellKey(KeyEvent.KEYCODE_TAB)
        assertEquals("g", cell()!!.text.toString())
        assertTrue(cell()!!.hasFocus())
        // Leaving the table gives the focus back to the editor.
        v.setSelection(src.length)
        idle()
        assertNull(cell())
        assertTrue(v.hasFocus())
        assertSame(v, v.editTarget())
    }

    @Test fun cellEditingFollowsModesAndSearch() {
        val src = "| a | b |\n|---|---|\n| c | d |\n\nend"
        v.setDocument(src, true, src.indexOf("d"))
        idle()
        assertEquals("d", cell()!!.text.toString())
        // Search shows the source of the row its current match is in.
        v.setSelection(src.length)
        idle()
        v.revealLine(src.indexOf("b"))
        assertEquals(listOf(-1, 1), rows())
        assertNull(cell())
        v.setSelection(src.indexOf("d"))
        idle()
        assertEquals("d", cell()!!.text.toString())
        v.setViewMode(MdStyler.MODE_SOURCE)
        idle()
        assertEquals(emptyList<Int>(), rows())
        assertNull(cell())
        v.setViewMode(MdStyler.MODE_READING)
        idle()
        assertEquals(listOf(-1, 0, 1), rows())
        assertNull(cell())
        v.setViewMode(MdStyler.MODE_LIVE)
        idle()
        assertEquals("d", cell()!!.text.toString())
        // A selection inside one cell is edited there; one that spans cells is a selection of source text.
        v.setSelection(src.indexOf("d"), src.indexOf("d") + 1)
        idle()
        assertEquals(0, cell()!!.selectionStart)
        assertEquals(1, cell()!!.selectionEnd)
        v.setSelection(src.indexOf("c"), src.indexOf("d") + 1)
        idle()
        assertNull(cell())
        // The rule under the header is no place for the cursor: it goes to the header.
        v.setSelection(src.indexOf("|---") + 2)
        idle()
        assertEquals("a", cell()!!.text.toString())
    }

    @Test fun keysMoveBetweenCells() {
        val src = "| a | b |\n|---|---|\n| c | d |\n\nend"
        v.setDocument(src, true, src.indexOf("a") + 1)
        idle()
        assertEquals("a", cell()!!.text.toString())
        cellKey(KeyEvent.KEYCODE_TAB)
        assertEquals("b", cell()!!.text.toString())
        cellKey(KeyEvent.KEYCODE_TAB) // skips the rule
        assertEquals("c", cell()!!.text.toString())
        cellKey(KeyEvent.KEYCODE_TAB, shift = true)
        assertEquals("b", cell()!!.text.toString())
        // Enter and the arrow keys keep the column.
        cellKey(KeyEvent.KEYCODE_ENTER)
        assertEquals("d", cell()!!.text.toString())
        cellKey(KeyEvent.KEYCODE_DPAD_UP)
        assertEquals("b", cell()!!.text.toString())
        cellKey(KeyEvent.KEYCODE_DPAD_DOWN)
        assertEquals("d", cell()!!.text.toString())
        // Enter on the last row adds one ...
        cellKey(KeyEvent.KEYCODE_ENTER)
        assertEquals("| a | b |\n|---|---|\n| c | d |\n|  |  |\n\nend", v.text.toString())
        assertEquals("", cell()!!.text.toString())
        assertEquals(v.text.indexOf("|  |  |") + 5, v.selectionStart)
        // ... and on a row that is still empty, it ends the table.
        cellKey(KeyEvent.KEYCODE_ENTER)
        assertEquals("| a | b |\n|---|---|\n| c | d |\n\n\nend", v.text.toString())
        assertNull(cell())
        assertEquals(src.indexOf("\n\nend") + 1, v.selectionStart)
        // The arrow keys leave the table at its ends.
        v.setSelection(src.indexOf("a"))
        idle()
        cellKey(KeyEvent.KEYCODE_DPAD_UP)
        assertEquals("a", cell()!!.text.toString()) // nothing above the first line
        v.setSelection(src.indexOf("d"))
        idle()
        cellKey(KeyEvent.KEYCODE_DPAD_DOWN)
        assertNull(cell())
        // Tab in the last cell adds a row.
        v.setDocument(src, true, src.indexOf("d"))
        idle()
        cellKey(KeyEvent.KEYCODE_TAB)
        assertEquals("| a | b |\n|---|---|\n| c | d |\n|  |  |\n\nend", v.text.toString())
        assertEquals("", cell()!!.text.toString())
    }

    @Test fun shortRowsGetTheirMissingCells() {
        val src = "| a | b | c |\n|---|---|---|\n| 1 |"
        v.setDocument(src, true, 0)
        idle()
        // The last row has one cell, the table three columns. Tap where the third would be.
        val row = v.text.getSpans(0, src.length, MdTableRow::class.java).single { it.row == 1 }
        val r = Rect()
        row.table.cellBounds(1, 2, r)
        val l = v.layout
        val line = l.getLineForOffset(src.length)
        val x = v.totalPaddingLeft + r.centerX().toFloat()
        val y = v.totalPaddingTop + l.getLineTop(line) + r.centerY().toFloat()
        val t = SystemClock.uptimeMillis()
        v.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0))
        v.dispatchTouchEvent(MotionEvent.obtain(t, t + 40, MotionEvent.ACTION_UP, x, y, 0))
        idle()
        val f = cell()!!
        assertEquals("", f.text.toString())
        // The field is over the third column, and nothing was written yet.
        assertTrue(f.left >= v.totalPaddingLeft + r.left - 1 && f.left <= v.totalPaddingLeft + r.left + 1)
        assertEquals(src, v.text.toString())
        f.text.append("3")
        idle()
        assertEquals("| a | b | c |\n|---|---|---|\n| 1 |  | 3 |", v.text.toString())
        assertEquals("3", cell()!!.text.toString())
    }

    @Test fun rowsAndColumnsAreInsertedAndDeleted() {
        val src = "| a | b |\n|:--|---|\n| c | d |\n| e | f |\n\nend"
        fun at(s: String, what: String) = s.indexOf(what) + 1
        fun run(cursor: String, action: (EditorView) -> Unit): String {
            v.setDocument(src, true, at(src, cursor))
            idle()
            v.tableCommand(action)
            idle()
            return v.text.toString()
        }
        // Rows
        assertEquals("| a | b |\n|:--|---|\n| c | d |\n|  |  |\n| e | f |\n\nend", run("d") { MdActions.tableInsertRow(it, true) })
        assertEquals("", cell()!!.text.toString())
        assertEquals(v.text.indexOf("|  |  |") + 5, v.selectionStart) // same column, in the new row
        assertEquals("| a | b |\n|:--|---|\n|  |  |\n| c | d |\n| e | f |\n\nend", run("c") { MdActions.tableInsertRow(it, false) })
        assertEquals(v.text.indexOf("|  |  |") + 2, v.selectionStart)
        assertEquals("| a | b |\n|:--|---|\n|  |  |\n| c | d |\n| e | f |\n\nend", run("a") { MdActions.tableInsertRow(it, true) })
        // Above the header: the old header becomes the first row of the body.
        assertEquals("|  |  |\n|:--|---|\n| a | b |\n| c | d |\n| e | f |\n\nend", run("b") { MdActions.tableInsertRow(it, false) })
        assertEquals(5, v.selectionStart)
        assertEquals("| a | b |\n|:--|---|\n| e | f |\n\nend", run("c") { MdActions.tableDeleteRow(it) })
        assertEquals("e", cell()!!.text.toString())
        assertEquals("| a | b |\n|:--|---|\n| c | d |\n\nend", run("f") { MdActions.tableDeleteRow(it) })
        assertEquals("d", cell()!!.text.toString())
        // Without the header, the first row of the body takes its place.
        assertEquals("| c | d |\n|:--|---|\n| e | f |\n\nend", run("a") { MdActions.tableDeleteRow(it) })
        assertEquals("c", cell()!!.text.toString())
        // Columns
        assertEquals("| a |  | b |\n| :-- | --- | --- |\n| c |  | d |\n| e |  | f |\n\nend", run("c") { MdActions.tableInsertColumn(it, true) })
        assertEquals("", cell()!!.text.toString())
        assertEquals(listOf(-1, 0, 1, 2), rows())
        assertEquals("|  | a | b |\n| --- | :-- | --- |\n|  | c | d |\n|  | e | f |\n\nend", run("e") { MdActions.tableInsertColumn(it, false) })
        assertEquals(v.text.indexOf("|  | e") + 2, v.selectionStart)
        assertEquals("| b |\n| --- |\n| d |\n| f |\n\nend", run("c") { MdActions.tableDeleteColumn(it) })
        assertEquals("d", cell()!!.text.toString())
        assertEquals("| a |\n| :-- |\n| c |\n| e |\n\nend", run("f") { MdActions.tableDeleteColumn(it) })
        assertEquals("e", cell()!!.text.toString())
        // Each command is one undo step.
        assertTrue(v.performUndo())
        assertEquals(src, v.text.toString())
        // Alignment: set, changed, and taken away again by choosing it a second time.
        assertEquals("| a | b |\n| :-- | :-: |\n| c | d |\n| e | f |\n\nend", run("d") { MdActions.tableAlign(it, 2) })
        assertEquals("d", cell()!!.text.toString())
        assertEquals("| a | b |\n| --- | --- |\n| c | d |\n| e | f |\n\nend", run("e") { MdActions.tableAlign(it, 1) })
        assertEquals("| a | b |\n| --: | --- |\n| c | d |\n| e | f |\n\nend", run("a") { MdActions.tableAlign(it, 3) })
        // The last row and the last column take the table with them.
        v.setDocument("| a |\n|---|\n\nend", true, 2)
        idle()
        v.tableCommand { MdActions.tableDeleteRow(it) }
        assertEquals("\n\nend", v.text.toString())
        v.setDocument("| a |\n|---|\n| b |\n\nend", true, 2)
        idle()
        v.tableCommand { MdActions.tableDeleteColumn(it) }
        assertEquals("\n\nend", v.text.toString())
    }
}
