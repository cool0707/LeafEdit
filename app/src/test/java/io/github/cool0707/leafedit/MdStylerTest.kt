package io.github.cool0707.leafedit

import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import io.github.cool0707.leafedit.md.MdCheckbox
import io.github.cool0707.leafedit.md.MdCodeLine
import io.github.cool0707.leafedit.md.MdHidden
import io.github.cool0707.leafedit.md.MdLink
import io.github.cool0707.leafedit.md.MdReveal
import io.github.cool0707.leafedit.md.MdSpan
import io.github.cool0707.leafedit.md.MdStyler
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
    }

    private fun dump(t: Spanned): List<String> = t.getSpans(0, t.length, MdSpan::class.java).map { sp ->
        val extra = when (sp) {
            is MdCodeLine -> "${sp.before}>${sp.after}"
            is MdCheckbox -> "${sp.checked}"
            is MdLink -> sp.url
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

    /** The heart of live preview: incremental re-styling must always equal styling from scratch. */
    @Test fun incrementalEqualsFullAfterRandomEdits() {
        val snippets = listOf(
            "a", " ", "\n", "\n\n", "```", "```\n", "~~~", "- ", "- [ ] ", "# ", "> ", "**", "*", "`", "---", "---\n",
            "[x](y)", "1. ", "\t", "==", "#tag ", "text more text", "|", "日本語", "\n```\ncode\n```\n",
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
