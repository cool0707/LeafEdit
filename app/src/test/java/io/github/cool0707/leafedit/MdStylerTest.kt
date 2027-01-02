package io.github.cool0707.leafedit

import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import io.github.cool0707.leafedit.md.MdCheckbox
import io.github.cool0707.leafedit.md.MdCodeLine
import io.github.cool0707.leafedit.md.MdHidden
import io.github.cool0707.leafedit.md.MdImage
import io.github.cool0707.leafedit.md.MdImageLine
import io.github.cool0707.leafedit.md.MdLink
import io.github.cool0707.leafedit.md.MdReveal
import io.github.cool0707.leafedit.md.MdSpan
import io.github.cool0707.leafedit.md.MdStyler
import io.github.cool0707.leafedit.md.MdTableLine
import io.github.cool0707.leafedit.md.MdTableRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Random

@RunWith(RobolectricTestRunner::class)
class MdStylerTest {
    private val host = object : MdStyler.Host {
        val p = TextPaint().apply { textSize = 40f }
        override fun measurePaint(): TextPaint = p
        override fun tabWidthPx(): Float = 80f
        override fun densityPx(dp: Float): Float = dp * 2
        override fun textColor(): Int = -0x1000000
        override fun lineSpacingMultiplier(): Float = 1.25f
        override fun tableWidthPx(): Int = 600
        val images = HashMap<String, MdImage>()
        override fun image(spec: String): MdImage = images.getOrPut(spec) { MdImage(spec) }
        override fun imageStatus(state: Int): String = "status$state"
        override fun requestBitmap(image: MdImage, widthPx: Int) = Unit
        override fun accentInkAt(y: Int): Int = -0xff8000
        override fun accentFillAt(y: Int): Int = -0xff8000
    }

    private fun dump(t: Spanned): List<String> = t.getSpans(0, t.length, MdSpan::class.java).map { sp ->
        val extra = when (sp) {
            is MdCodeLine -> "${sp.before}>${sp.after}"
            is MdCheckbox -> "${sp.checked}"
            is MdLink -> sp.url
            is MdTableLine -> "${sp.delimiter}"
            is MdTableRow -> "${sp.row}/${sp.drawTop}"
            is MdImageLine -> "${sp.collapsed}"
            else -> ""
        }
        "${sp.javaClass.simpleName}[${t.getSpanStart(sp)},${t.getSpanEnd(sp)}]$extra"
    }.sorted()

    private val sample = """
        ---
        title: test
        ---
        # Heading one

        Some **bold** and *italic* text with `code` and a [link](https://example.com).

        - item one
        - [ ] task
        - [x] done
        	- nested

        1. first
        2. second

        > quote line
        > > nested

        ```kotlin
        val x = 1 // **not bold**

        ```

        | a | b |
        |---|---|

        ---
        Last line #tag ==mark== ~~gone~~
    """.trimIndent()

    @Test fun liveModeHidesMarkersExceptOnCursorLine() {
        val s = MdStyler(host)
        val text = SpannableStringBuilder("# Title\nplain **bold**\n")
        s.styleAll(text, 0)
        // Line 0 is revealed: its "# " is not hidden. Line 1 is not: both "**" are hidden.
        val hidden = text.getSpans(0, text.length, MdHidden::class.java).map { text.getSpanStart(it) to text.getSpanEnd(it) }.sortedBy { it.first }
        assertEquals(listOf(14 to 16, 20 to 22), hidden)
        assertEquals(1, text.getSpans(0, text.length, MdReveal::class.java).size)

        s.updateReveal(text, 10)
        val hidden2 = text.getSpans(0, text.length, MdHidden::class.java).map { text.getSpanStart(it) to text.getSpanEnd(it) }
        assertEquals(listOf(0 to 2), hidden2)
    }

    @Test fun sourceAndReadingModes() {
        val s = MdStyler(host)
        s.mode = MdStyler.MODE_SOURCE
        val a = SpannableStringBuilder(sample)
        s.styleAll(a, 0)
        assertEquals(0, a.getSpans(0, a.length, MdHidden::class.java).size)
        assertEquals(0, a.getSpans(0, a.length, MdCheckbox::class.java).size)

        s.mode = MdStyler.MODE_READING
        val b = SpannableStringBuilder(sample)
        s.styleAll(b, 0)
        assertEquals(0, b.getSpans(0, b.length, MdReveal::class.java).size)
        assertEquals(2, b.getSpans(0, b.length, MdCheckbox::class.java).size)
    }

    @Test fun hideAllMatchesReadingStyling() {
        val s = MdStyler(host)
        val a = SpannableStringBuilder(sample)
        s.styleAll(a, 30)
        s.mode = MdStyler.MODE_READING
        s.hideAll(a)
        val b = SpannableStringBuilder(sample)
        s.styleAll(b, -1)
        assertEquals(dump(b), dump(a))
    }

    private fun rows(t: Spanned): List<String> = t.getSpans(0, t.length, MdTableRow::class.java)
        .sortedBy { t.getSpanStart(it) }
        .map { "${it.row}@${t.getSpanStart(it)}" + if (it.drawTop) "^" else "" }

    @Test fun tablesStayRenderedUnderTheCursor() {
        val s = MdStyler(host)
        val src = "| a | b |\n|---|:-:|\n| 1 | **2** |\n| 3 | 4 |\n\ntext"
        val text = SpannableStringBuilder(src)
        s.styleAll(text, src.length)
        // Header, rule in place of the delimiter row, two body rows; only the header draws its top border.
        assertEquals(listOf("0@0^", "-1@10", "1@20", "2@34"), rows(text))
        // Rendered lines keep no inline styling of their own: it lives in the table's cell layouts.
        assertEquals(0, text.getSpans(0, src.indexOf("\n\ntext"), MdHidden::class.java).size)

        // Cursor into the first body row: the row stays rendered (its cells are edited one by one).
        s.updateReveal(text, 22)
        assertEquals(listOf("0@0^", "-1@10", "1@20", "2@34"), rows(text))
        assertEquals(20, text.getSpanStart(text.getSpans(0, text.length, MdReveal::class.java).single()))
        // Search asks for the source of the row its match is in: that line turns back into text.
        s.updateReveal(text, 22, true)
        assertEquals(listOf("0@0^", "-1@10", "2@34^"), rows(text))
        assertTrue(text.getSpans(0, text.length, MdReveal::class.java).single().source)
        // It stays that way while the cursor is on it, and is rendered again once it has left.
        s.updateReveal(text, 23)
        assertEquals(listOf("0@0^", "-1@10", "2@34^"), rows(text))
        s.updateReveal(text, src.length)
        assertEquals(listOf("0@0^", "-1@10", "1@20", "2@34"), rows(text))
        s.updateReveal(text, 22)

        // Breaking the delimiter row turns everything back into source text.
        text.replace(10, 13, "xyz")
        assertTrue(s.restyle(text, 10, 13, 22))
        assertEquals(emptyList<String>(), rows(text))
        text.replace(10, 13, "|--")
        assertTrue(s.restyle(text, 10, 13, 22))
        assertEquals(listOf("0@0^", "-1@10", "1@20", "2@34"), rows(text))
    }

    @Test fun theCellBeingEditedIsMeasuredWithItsSource() {
        val s = MdStyler(host)
        val src = "| a | b |\n|---|---|\n| **c** | d |"
        val text = SpannableStringBuilder(src)
        s.styleAll(text, 0)
        val row = text.getSpans(0, src.length, MdTableRow::class.java).single { it.row == 1 }
        val before = android.graphics.Rect()
        row.table.cellBounds(1, 0, before)
        // The field over the cell shows "**c**", markers and all: the column has to be that wide.
        val mark = Any()
        text.setSpan(mark, 20, 20, android.text.Spanned.SPAN_MARK_MARK)
        s.cellEdit = MdStyler.CellEdit(mark, 0, "**c**")
        s.refreshTable(text, 20)
        val edited = text.getSpans(0, src.length, MdTableRow::class.java).single { it.row == 1 }
        val during = android.graphics.Rect()
        edited.table.cellBounds(1, 0, during)
        assertTrue(during.width() > before.width())
        s.cellEdit = null
        text.removeSpan(mark)
        s.refreshTable(text, 20)
        val after = android.graphics.Rect()
        text.getSpans(0, src.length, MdTableRow::class.java).single { it.row == 1 }.table.cellBounds(1, 0, after)
        assertEquals(before.width(), after.width())
    }

    @Test fun thingsThatAreNotTables() {
        val s = MdStyler(host)
        for (src in listOf(
            "| a | b |\n| 1 | 2 |\n\nx", // no delimiter row
            "| a | b |\n|---|\n| 1 | 2 |\n\nx", // column count differs
            "```\n| a |\n|---|\n```\n\nx", // inside a code block
            "> | a |\n> |---|\n\nx", // inside a quote
        )) {
            val text = SpannableStringBuilder(src)
            s.styleAll(text, src.length)
            assertEquals(src, emptyList<String>(), rows(text))
        }
        s.mode = MdStyler.MODE_SOURCE
        val text = SpannableStringBuilder("| a |\n|---|\n\nx")
        s.styleAll(text, text.length)
        assertEquals(emptyList<String>(), rows(text))
        s.mode = MdStyler.MODE_READING
        val read = SpannableStringBuilder("| a |\n|---|\n| b |")
        s.styleAll(read, 0)
        assertEquals(listOf("0@0^", "-1@6", "1@12"), rows(read))
    }

    private fun pictures(t: Spanned): List<String> = t.getSpans(0, t.length, MdImageLine::class.java)
        .sortedBy { t.getSpanStart(it) }
        .map { "${t.getSpanStart(it)}" + if (it.collapsed) "c" else "" }

    @Test fun picturesReplaceTheirLineOrGoBelowIt() {
        val s = MdStyler(host)
        val src = "![one](a.png)\ntext ![two](b.png) more\n- ![three](c.png)\n> ![[d.png]] ![e](e.png)\n| ![t](t.png) |\n|---|\nend"
        val text = SpannableStringBuilder(src)
        s.styleAll(text, src.length)
        // A line of nothing but pictures collapses to them (also inside a quote); with other
        // visible content (text, a list bullet) the pictures go below it. None in table rows.
        assertEquals(listOf("0c", "14", "38", "56c"), pictures(text))
        assertEquals(setOf("a.png", "b.png", "c.png", "d.png", "e.png"), host.images.keys)
        // The embed syntax itself is hidden text.
        val hidden = text.getSpans(0, 13, MdHidden::class.java).single()
        assertEquals(0 to 13, text.getSpanStart(hidden) to text.getSpanEnd(hidden))

        // Cursor on the first line: its source shows, the picture stays (below the source).
        s.updateReveal(text, 3)
        assertEquals(listOf("0", "14", "38", "56c"), pictures(text))
        assertEquals(0, text.getSpans(0, 13, MdHidden::class.java).size)

        s.mode = MdStyler.MODE_SOURCE
        val plain = SpannableStringBuilder(src)
        s.styleAll(plain, 0)
        assertEquals(emptyList<String>(), pictures(plain))
    }

    /** The heart of live preview: incremental re-styling must always equal styling from scratch. */
    @Test fun incrementalEqualsFullAfterRandomEdits() {
        val snippets = listOf(
            "a", " ", "\n", "\n\n", "```", "```\n", "~~~", "- ", "- [ ] ", "# ", "> ", "**", "*", "`", "---", "---\n",
            "[x](y)", "1. ", "\t", "==", "#tag ", "text more text", "|", "日本語", "\n```\ncode\n```\n",
            "| a | b |\n", "|---|---|\n", "| x | **y** |", "\n| h |\n|:-:|\n| c |\n", "|-|-|",
            "![a](p.png)", "\n![[q.png|80]]\n", "<img src=r.png>", "![", "](", ")",
        )
        for (seed in 1..12) {
            val rnd = Random(seed.toLong())
            val s = MdStyler(host)
            val text = SpannableStringBuilder(if (seed % 3 == 0) "" else sample)
            var cursor = 0
            s.styleAll(text, cursor)
            repeat(250) { step ->
                val len = text.length
                val start = rnd.nextInt(len + 1)
                val inserted: String
                if (len > 0 && rnd.nextInt(3) == 0) {
                    val end = (start + rnd.nextInt(12)).coerceAtMost(len)
                    text.delete(start, end)
                    inserted = ""
                } else if (len > 0 && rnd.nextInt(6) == 0) {
                    val end = (start + rnd.nextInt(40)).coerceAtMost(len)
                    inserted = snippets[rnd.nextInt(snippets.size)]
                    text.replace(start, end, inserted)
                } else {
                    inserted = snippets[rnd.nextInt(snippets.size)]
                    text.insert(start, inserted)
                }
                cursor = start + inserted.length
                val ok = s.restyle(text, start, start + inserted.length, cursor)
                assertTrue(ok)
                s.updateReveal(text, cursor)
                if (rnd.nextInt(4) == 0) {
                    cursor = rnd.nextInt(text.length + 1)
                    s.updateReveal(text, cursor)
                }
                val fresh = SpannableStringBuilder(text.toString())
                s.styleAll(fresh, cursor)
                assertEquals("seed $seed step $step text=<${text.toString().replace("\n", "\\n")}>", dump(fresh), dump(text))
            }
        }
    }
}
