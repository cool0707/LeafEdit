package io.github.cool0707.leafedit

import android.graphics.Paint
import android.text.SpannableStringBuilder
import android.text.TextPaint
import io.github.cool0707.leafedit.md.MdImage
import io.github.cool0707.leafedit.md.MdStyler
import io.github.cool0707.leafedit.md.MdTableRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MdTableTest {
    private var width = 4000
    private val host = object : MdStyler.Host {
        val p = TextPaint().apply { textSize = 40f }
        override fun measurePaint(): TextPaint = p
        override fun tabWidthPx(): Float = 80f
        override fun densityPx(dp: Float): Float = dp * 2
        override fun textColor(): Int = -0x1000000
        override fun lineSpacingMultiplier(): Float = 1.25f
        override fun tableWidthPx(): Int = width
        val images = HashMap<String, MdImage>()
        override fun image(spec: String): MdImage = images.getOrPut(spec) { MdImage(spec) }
        override fun imageStatus(state: Int): String = "status$state"
        override fun requestBitmap(image: MdImage, widthPx: Int) = Unit
        override fun accentInkAt(y: Int): Int = -0xff8000
        override fun accentFillAt(y: Int): Int = -0xff8000
    }

    private fun render(src: String): Pair<SpannableStringBuilder, List<MdTableRow>> {
        val s = MdStyler(host)
        s.mode = MdStyler.MODE_READING
        val text = SpannableStringBuilder(src)
        s.styleAll(text, -1)
        return text to text.getSpans(0, text.length, MdTableRow::class.java).sortedBy { text.getSpanStart(it) }
    }

    private fun size(text: CharSequence, row: MdTableRow): Pair<Int, Int> {
        val fm = Paint.FontMetricsInt()
        val w = row.getSize(host.p, text, 0, 0, fm)
        return w to (fm.descent - fm.ascent)
    }

    @Test fun wideTablesWrapTheirCellsToFitTheWidth() {
        val long = "several words that do not fit ".repeat(6).trim()
        val (text, rows) = render("| k | text |\n|---|---|\n| a | $long |\n| b | short |")
        assertEquals(4, rows.size)
        val (naturalWidth, oneLine) = size(text, rows[3])
        assertTrue(naturalWidth > 1000)
        assertEquals(naturalWidth, size(text, rows[2]).first)
        assertEquals(oneLine, size(text, rows[2]).second)

        // Same table in a narrow window (e.g. the folded screen): it shrinks to fit and the long cell wraps.
        width = 500
        val (w, h) = size(text, rows[2])
        assertTrue("width $w", w <= 500)
        assertTrue("height $h vs $oneLine", h >= oneLine * 3)
        // The short row and the header are not affected by the wrapped one.
        assertEquals(oneLine, size(text, rows[3]).second)
        assertEquals(w, size(text, rows[0]).first)
        // The rule under the header is just a few pixels high.
        assertTrue(size(text, rows[1]).second <= 4)
    }

    @Test fun narrowTablesKeepTheirNaturalWidth() {
        val (text, rows) = render("| a | b |\n|:-:|--:|\n| 1 | 2 |")
        val (w, _) = size(text, rows[0])
        assertTrue("width $w", w in 100..400)
        width = 3000
        assertEquals(w, size(text, rows[0]).first)
    }

    @Test fun tapsMapToTheCellUnderTheFinger() {
        val src = "| first | second |\n|---|---|\n| x | yy |"
        val (text, rows) = render(src)
        val w = size(text, rows[0]).first
        val body = src.lastIndexOf("| x")
        // Offsets are relative to the line start and point at the end of the cell's content.
        assertEquals(src.indexOf("x") + 1 - body, rows[2].offsetForX(5f))
        assertEquals(src.indexOf("yy") + 2 - body, rows[2].offsetForX(w - 5f))
        assertEquals(src.indexOf("first") + 5, rows[0].offsetForX(5f))
        assertEquals(0, rows[1].offsetForX(5f))
    }
}
