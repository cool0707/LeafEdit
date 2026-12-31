package io.github.cool0707.leafedit

import android.app.Activity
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
    private var edits = 0
    private val imageActions = ArrayList<Int>()

    @Before fun setUp() {
        // Attached to a window, as in the app: posted work (reveal updates, full re-styling) needs it.
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        v = EditorView(activity)
        activity.setContentView(v)
        v.listener = object : EditorView.Listener {
            override fun onTextEdited() { edits++ }
            override fun onOpenLink(url: String) = Unit
            override fun onZoom(deltaSp: Int) = Unit
            override fun onImagesReflow() = Unit
            override fun onImageAction(state: Int) { imageActions.add(state) }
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

    @Test fun tableRowsFollowTheCursor() {
        val src = "| a | b |\n|---|---|\n| c | d |\n\nend"
        v.setDocument(src, true, src.length)
        idle()
        assertEquals(3, v.text.getSpans(0, src.length, MdTableRow::class.java).size)
        v.setSelection(src.indexOf("c"))
        idle()
        val rows = v.text.getSpans(0, src.length, MdTableRow::class.java).map { it.row }.sorted()
        assertEquals(listOf(-1, 0), rows)
        // Search shows the source of the row its current match is in, wherever the cursor is.
        v.setSelection(src.length)
        idle()
        v.revealLine(src.indexOf("b"))
        assertEquals(listOf(-1, 1), v.text.getSpans(0, src.length, MdTableRow::class.java).map { it.row }.sorted())
        v.setViewMode(MdStyler.MODE_SOURCE)
        idle()
        assertEquals(0, v.text.getSpans(0, src.length, MdTableRow::class.java).size)
        v.setViewMode(MdStyler.MODE_READING)
        idle()
        assertEquals(3, v.text.getSpans(0, src.length, MdTableRow::class.java).size)
    }
}
