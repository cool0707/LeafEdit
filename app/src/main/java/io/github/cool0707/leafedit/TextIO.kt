package io.github.cool0707.leafedit

import android.content.ContentResolver
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/** Reading/writing text files while preserving their encoding, BOM and line endings. */
object TextIO {
    const val MAX_BYTES = 16 * 1024 * 1024

    class TooLargeException : IOException("file too large")
    class NotTextException : IOException("not a text file")

    class Decoded(
        @JvmField val text: String,
        @JvmField val charset: Charset,
        @JvmField val bom: Boolean,
        /** "\n", "\r\n" or "\r" */
        @JvmField val eol: String,
    )

    /** Encodings offered in the UI; the second element is whether a BOM is written. */
    val ENCODINGS: List<Pair<String, Boolean>> = listOf(
        "UTF-8" to false,
        "UTF-8" to true,
        "UTF-16LE" to true,
        "UTF-16BE" to true,
        "Shift_JIS" to false,
        "EUC-JP" to false,
        "windows-1252" to false,
    )

    fun encodingLabel(charset: Charset, bom: Boolean): String {
        val n = charset.name()
        return when {
            n.equals("UTF-8", true) -> if (bom) "UTF-8 (BOM)" else "UTF-8"
            n.equals("windows-31j", true) || n.equals("Shift_JIS", true) -> "Shift_JIS"
            else -> n
        }
    }

    fun charsetOrNull(name: String): Charset? = try {
        // Prefer the Windows variant of Shift_JIS: it is what "Shift_JIS" files almost always are.
        if (name.equals("Shift_JIS", true)) {
            try { Charset.forName("windows-31j") } catch (_: Exception) { Charset.forName("Shift_JIS") }
        } else Charset.forName(name)
    } catch (_: Exception) {
        null
    }

    fun decode(b: ByteArray, forced: Charset? = null): Decoded {
        var off = 0
        var bomCs: Charset? = null
        if (b.size >= 3 && b[0] == 0xEF.toByte() && b[1] == 0xBB.toByte() && b[2] == 0xBF.toByte()) {
            bomCs = StandardCharsets.UTF_8; off = 3
        } else if (b.size >= 2 && b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte()) {
            bomCs = StandardCharsets.UTF_16LE; off = 2
        } else if (b.size >= 2 && b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte()) {
            bomCs = StandardCharsets.UTF_16BE; off = 2
        }
        val cs: Charset
        val bom: Boolean
        if (forced != null) {
            cs = forced
            bom = bomCs != null && bomCs == forced
            if (!bom) off = 0
        } else if (bomCs != null) {
            cs = bomCs
            bom = true
        } else {
            val probe = minOf(b.size, 8192)
            for (i in 0 until probe) if (b[i] == 0.toByte()) throw NotTextException()
            cs = detect(b)
            bom = false
        }
        val raw = String(b, off, b.size - off, cs)
        return normalize(raw, cs, bom)
    }

    private fun normalize(raw: String, cs: Charset, bom: Boolean): Decoded {
        var crlf = 0
        var cr = 0
        var lf = 0
        var i = 0
        val n = raw.length
        while (i < n) {
            val c = raw[i]
            if (c == '\r') {
                if (i + 1 < n && raw[i + 1] == '\n') { crlf++; i++ } else cr++
            } else if (c == '\n') lf++
            i++
        }
        val eol = if (crlf > lf && crlf >= cr) "\r\n" else if (cr > lf && cr > crlf) "\r" else "\n"
        val text = if (crlf == 0 && cr == 0) raw else raw.replace("\r\n", "\n").replace('\r', '\n')
        return Decoded(text, cs, bom, eol)
    }

    private fun detect(b: ByteArray): Charset {
        val len = minOf(b.size, 256 * 1024)
        if (strictOk(b, len, StandardCharsets.UTF_8) != null) return StandardCharsets.UTF_8
        val sjis = charsetOrNull("Shift_JIS")
        val euc = charsetOrNull("EUC-JP")
        val s = if (sjis != null) strictOk(b, len, sjis) else null
        val e = if (euc != null) strictOk(b, len, euc) else null
        if (s != null && e != null) return if (oddness(s) <= oddness(e)) sjis!! else euc!!
        if (s != null) return sjis!!
        if (e != null) return euc!!
        return charsetOrNull("windows-1252") ?: StandardCharsets.ISO_8859_1
    }

    /** Decodes strictly; null when the bytes are not valid in [cs]. A truncated final character is fine. */
    private fun strictOk(b: ByteArray, len: Int, cs: Charset): CharBuffer? {
        val dec = cs.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        val out = CharBuffer.allocate(len + 16)
        val r = dec.decode(ByteBuffer.wrap(b, 0, len), out, false)
        if (r.isError) return null
        out.flip()
        return out
    }

    /** Text wrongly decoded as the other Japanese encoding is full of half-width katakana / odd symbols. */
    private fun oddness(c: CharBuffer): Int {
        var odd = 0
        for (i in 0 until c.length) {
            val ch = c[i]
            if (ch in '\uFF61'..'\uFF9F' || ch in '\u0080'..'\u00FF' || ch in '\uE000'..'\uF8FF') odd++
        }
        return odd
    }

    fun canEncode(text: String, charset: Charset): Boolean =
        try { charset.newEncoder().canEncode(text) } catch (_: Exception) { true }

    fun encode(text: String, charset: Charset, bom: Boolean, eol: String): ByteArray {
        val s = if (eol == "\n") text else text.replace("\n", eol)
        val body = s.toByteArray(charset)
        if (!bom) return body
        val mark = when (charset.name().uppercase()) {
            "UTF-8" -> byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
            "UTF-16LE" -> byteArrayOf(0xFF.toByte(), 0xFE.toByte())
            "UTF-16BE" -> byteArrayOf(0xFE.toByte(), 0xFF.toByte())
            else -> return body
        }
        return mark + body
    }

    @Throws(IOException::class)
    fun read(cr: ContentResolver, uri: Uri): ByteArray {
        val input = cr.openInputStream(uri) ?: throw FileNotFoundException(uri.toString())
        input.use {
            val out = ByteArrayOutputStream(maxOf(8192, minOf(it.available(), MAX_BYTES)))
            val buf = ByteArray(64 * 1024)
            var total = 0
            while (true) {
                val n = it.read(buf)
                if (n < 0) break
                total += n
                if (total > MAX_BYTES) throw TooLargeException()
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }

    @Throws(IOException::class)
    fun write(cr: ContentResolver, uri: Uri, bytes: ByteArray) {
        var out: OutputStream? = null
        // "wt" truncates; some providers only understand "rwt" or plain "w".
        for (mode in arrayOf("wt", "rwt", "w")) {
            try {
                out = cr.openOutputStream(uri, mode)
                if (out != null) break
            } catch (e: FileNotFoundException) {
                if (mode == "w") throw e
            } catch (e: IllegalArgumentException) {
                if (mode == "w") throw IOException(e)
            } catch (e: UnsupportedOperationException) {
                if (mode == "w") throw IOException(e)
            }
        }
        val stream = out ?: throw FileNotFoundException(uri.toString())
        stream.use {
            it.write(bytes)
            it.flush()
            if (it is FileOutputStream) {
                // Guard against providers whose "w" does not truncate.
                try { it.channel.truncate(bytes.size.toLong()) } catch (_: Exception) { }
            }
        }
    }
}
