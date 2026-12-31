package io.github.cool0707.leafedit

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

class TextIOTest {
    private val jp = "日本語のテキスト。吾輩は猫である。名前はまだ無い。\nカタカナとひらがなと漢字、ｶﾀｶﾅは少し。\n"

    @Test fun utf8RoundTrip() {
        val bytes = jp.toByteArray(StandardCharsets.UTF_8)
        val d = TextIO.decode(bytes)
        assertEquals(jp, d.text)
        assertEquals("UTF-8", d.charset.name())
        assertFalse(d.bom)
        assertEquals("\n", d.eol)
        assertArrayEquals(bytes, TextIO.encode(d.text, d.charset, d.bom, d.eol))
    }

    @Test fun utf8BomAndCrlfArePreserved() {
        val src = "a\r\nb\r\nc"
        val bytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + src.toByteArray()
        val d = TextIO.decode(bytes)
        assertEquals("a\nb\nc", d.text)
        assertTrue(d.bom)
        assertEquals("\r\n", d.eol)
        assertArrayEquals(bytes, TextIO.encode(d.text, d.charset, d.bom, d.eol))
    }

    @Test fun utf16WithBom() {
        val bytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + jp.toByteArray(StandardCharsets.UTF_16LE)
        val d = TextIO.decode(bytes)
        assertEquals(jp, d.text)
        assertEquals("UTF-16LE", d.charset.name())
        assertArrayEquals(bytes, TextIO.encode(d.text, d.charset, d.bom, d.eol))
    }

    @Test fun shiftJisIsDetected() {
        val cs = Charset.forName("windows-31j")
        val bytes = jp.toByteArray(cs)
        val d = TextIO.decode(bytes)
        assertEquals(jp, d.text)
        assertEquals("Shift_JIS", TextIO.encodingLabel(d.charset, d.bom))
        assertArrayEquals(bytes, TextIO.encode(d.text, d.charset, d.bom, d.eol))
    }

    @Test fun eucJpIsDetected() {
        val text = "日本語のテキスト。吾輩は猫である。名前はまだ無い。\n"
        val bytes = text.toByteArray(Charset.forName("EUC-JP"))
        val d = TextIO.decode(bytes)
        assertEquals(text, d.text)
        assertEquals("EUC-JP", d.charset.name())
    }

    @Test fun forcedCharsetWins() {
        val bytes = jp.toByteArray(Charset.forName("EUC-JP"))
        val d = TextIO.decode(bytes, Charset.forName("EUC-JP"))
        assertEquals(jp, d.text)
    }

    @Test fun binaryIsRejected() {
        assertThrows(TextIO.NotTextException::class.java) { TextIO.decode(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0, 0, 0, 8)) }
    }

    @Test fun emptyFile() {
        val d = TextIO.decode(ByteArray(0))
        assertEquals("", d.text)
        assertEquals("UTF-8", d.charset.name())
    }

    @Test fun unencodableIsReported() {
        assertFalse(TextIO.canEncode("emoji 🍃", Charset.forName("windows-31j")))
        assertTrue(TextIO.canEncode("日本語", Charset.forName("windows-31j")))
    }
}
