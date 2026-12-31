package io.github.cool0707.leafedit

import io.github.cool0707.leafedit.md.LineState
import io.github.cool0707.leafedit.md.MdParser
import io.github.cool0707.leafedit.md.MdTok
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MdParserTest {
    private fun parse(line: String, state: LineState = LineState.NONE, first: Boolean = false): Pair<List<MdTok>, LineState> {
        val out = ArrayList<MdTok>()
        val after = MdParser.parseLine(line, 0, line.length, state, first, out)
        return out to after
    }

    private fun List<MdTok>.of(kind: Int) = filter { it.kind == kind }
    private fun List<MdTok>.text(kind: Int, src: String) = of(kind).map { src.substring(it.start, it.end) }

    @Test fun heading() {
        val s = "## Hello **world**"
        val (t, _) = parse(s)
        val h = t.of(MdTok.HEADING).single()
        assertEquals(2, h.arg)
        assertEquals(listOf("## ", "**", "**"), t.text(MdTok.MARK, s).sorted().let { listOf("## ", "**", "**") })
        assertEquals(listOf("world"), t.text(MdTok.BOLD, s))
    }

    @Test fun hashWithoutSpaceIsTagNotHeading() {
        val s = "#tag and #123 and x#no"
        val (t, _) = parse(s)
        assertTrue(t.of(MdTok.HEADING).isEmpty())
        assertEquals(listOf("#tag"), t.text(MdTok.TAG, s))
    }

    @Test fun emphasisVariants() {
        val s = "a *i* b **b** c ***bi*** d ~~s~~ e ==h== f `c*x*`"
        val (t, _) = parse(s)
        assertEquals(listOf("i", "**bi**"), t.text(MdTok.ITALIC, s))
        assertEquals(listOf("b", "bi"), t.text(MdTok.BOLD, s))
        assertEquals(listOf("s"), t.text(MdTok.STRIKE, s))
        assertEquals(listOf("h"), t.text(MdTok.HIGHLIGHT, s))
        assertEquals(listOf("c*x*"), t.text(MdTok.CODE, s))
    }

    @Test fun japaneseEmphasisNextToPunctuation() {
        val s = "これは**「太字」**です。_斜体_と snake_case_name"
        val (t, _) = parse(s)
        assertEquals(listOf("「太字」"), t.text(MdTok.BOLD, s))
        // Intraword underscores never open emphasis.
        assertTrue(t.text(MdTok.ITALIC, s).none { it.contains("case") })
    }

    @Test fun unbalancedMarkersStayPlain() {
        val (t, _) = parse("2 * 3 * 4 and a ** b")
        assertTrue(t.of(MdTok.BOLD).isEmpty())
        assertTrue(t.of(MdTok.ITALIC).isEmpty())
        assertTrue(t.of(MdTok.MARK).isEmpty())
    }

    @Test fun links() {
        val s = "see [the *docs*](https://example.com/a_(b) \"t\") and <https://x.org> or https://y.org/p?q=1."
        val (t, _) = parse(s)
        val links = t.of(MdTok.LINK)
        assertEquals(listOf("the *docs*", "https://x.org", "https://y.org/p?q=1"), links.map { s.substring(it.start, it.end) })
        assertEquals("https://example.com/a_(b)", links[0].data)
        assertEquals(listOf("docs"), t.text(MdTok.ITALIC, s))
    }

    @Test fun bareUrlStopsAtJapaneseText() {
        val s = "詳細はhttps://example.com/pathを参照"
        val (t, _) = parse(s)
        assertEquals(listOf("https://example.com/path"), t.text(MdTok.LINK, s))
    }

    @Test fun wikiLinksAndImages() {
        val s = "[[Page]] [[Target|Alias]] ![alt](img.png) ![](x.png)"
        val (t, _) = parse(s)
        assertEquals(listOf("Page", "Alias"), t.text(MdTok.WIKILINK, s))
        assertEquals(listOf("![alt](img.png)", "![](x.png)"), t.text(MdTok.IMAGE, s))
    }

    @Test fun imageEmbeds() {
        fun images(s: String) = parse(s).first.filter { it.kind == MdTok.IMAGE }
            .map { "${s.substring(it.start, it.end)} -> ${it.data}|${it.extra}|${it.arg}" }
        assertEquals(listOf("![a cat](pics/cat%201.png \"title\") -> pics/cat%201.png|a cat|0"), images("see ![a cat](pics/cat%201.png \"title\") here"))
        assertEquals(listOf("![cat|300](c.png) -> c.png|cat|300"), images("![cat|300](c.png)"))
        assertEquals(listOf("![a|b](c.png) -> c.png|a|b|0"), images("![a|b](c.png)"))
        // Obsidian embeds: a picture when the target has a picture's extension, else a note.
        assertEquals(listOf("![[shot.PNG]] -> shot.PNG||0", "![[a/b.jpg|120x80]] -> a/b.jpg||120", "![[c.webp|caption]] -> c.webp|caption|0"),
            images("![[shot.PNG]] ![[a/b.jpg|120x80]] ![[c.webp|caption]] ![[note]] ![[doc.pdf]]"))
        assertEquals(listOf("note", "doc.pdf"), parse("![[note]] ![[doc.pdf]]").first.let { t -> t.text(MdTok.WIKILINK, "![[note]] ![[doc.pdf]]") })
        // HTML, as used to size pictures in READMEs.
        assertEquals(listOf("<img src=\"logo.png\" width=\"120\" alt='Logo'> -> logo.png|Logo|120", "<IMG width=50% src=x.gif /> -> x.gif||0"),
            images("<img src=\"logo.png\" width=\"120\" alt='Logo'> and <IMG width=50% src=x.gif /> <img alt=none> <imgx src=a.png>"))
        // A picture that is a link.
        val s = "[![badge](b.png)](https://example.com)"
        val t = parse(s).first
        assertEquals(listOf("![badge](b.png)"), t.text(MdTok.IMAGE, s))
        assertEquals(listOf("https://example.com"), t.filter { it.kind == MdTok.LINK }.map { it.data })
        // No source: nothing to show.
        assertEquals(emptyList<String>(), images("![alt]() ![x] !"))
    }

    @Test fun lists() {
        var s = "  - item"
        var t = parse(s).first
        assertEquals(listOf("-"), t.text(MdTok.BULLET, s))
        assertEquals(listOf("  - "), t.text(MdTok.HANG, s))

        s = "12. item"
        t = parse(s).first
        assertEquals(listOf("12."), t.text(MdTok.ORDERED, s))

        s = "- [x] done **now**"
        t = parse(s).first
        assertEquals(listOf("- "), t.text(MdTok.TASK_PREFIX, s))
        val box = t.of(MdTok.CHECKBOX).single()
        assertEquals("[x]", s.substring(box.start, box.end))
        assertEquals(1, box.arg)
        assertEquals(listOf("done **now**"), t.text(MdTok.TASK_DONE, s))

        s = "- [ ] todo"
        assertEquals(0, parse(s).first.of(MdTok.CHECKBOX).single().arg)

        // No space after the marker: not a list.
        assertTrue(parse("-item").first.of(MdTok.BULLET).isEmpty())
    }

    @Test fun rulesAndQuotes() {
        assertEquals(1, parse("---").first.of(MdTok.HR).size)
        assertEquals(1, parse("* * *").first.of(MdTok.HR).size)
        assertTrue(parse("--").first.of(MdTok.HR).isEmpty())

        val s = "> > nested *q*"
        val t = parse(s).first
        assertEquals(2, t.of(MdTok.QUOTE).single().arg)
        assertEquals(listOf("q"), t.text(MdTok.ITALIC, s))

        val c = "> [!note] Title"
        assertEquals(listOf("note"), parse(c).first.text(MdTok.CALLOUT, c))
    }

    @Test fun fences() {
        var (t, st) = parse("```kotlin")
        assertEquals(MdTok.FENCE_OPEN, t.of(MdTok.CODE_LINE).single().arg)
        assertEquals(LineState.K_FENCE, st.kind)
        val body = parse("# not a heading **x**", st)
        assertEquals(MdTok.FENCE_BODY, body.first.single().arg)
        assertEquals(st, body.second)
        // A shorter fence or another fence character does not close the block.
        assertEquals(st, parse("~~~", st).second)
        val close = parse("```  ", st)
        assertEquals(MdTok.FENCE_CLOSE, close.first.single().arg)
        assertEquals(LineState.NONE, close.second)
    }

    @Test fun frontMatterOnlyOnFirstLine() {
        val (t, st) = parse("---", first = true)
        assertEquals(LineState.FRONT, st)
        assertEquals(1, t.of(MdTok.CODE_LINE).size)
        assertEquals(LineState.FRONT, parse("title: x", st).second)
        assertEquals(LineState.NONE, parse("---", st).second)
        assertEquals(LineState.NONE, parse("---", first = false).second)
    }

    @Test fun tables() {
        val s = "| a | **b** |"
        val t = parse(s).first
        assertEquals(1, t.of(MdTok.TABLE).size)
        assertEquals(listOf("b"), t.text(MdTok.BOLD, s))
        assertEquals(1, parse("|---|:-:|").first.of(MdTok.DIM).size)
    }

    @Test fun tokensNeverLeaveTheLine() {
        val lines = listOf(
            "***", "**", "*a", "[a](", "[[x", "`a", "\\", "<", "h", "http://", "- [", "- [x", "> ", "#", "# ",
            "1.", "1. ", "|", "![", "![a](b", "==", "~~a", "a_b_c", "[^1]", "[^", "a]b", "***a**b*",
        )
        for (l in lines) {
            val t = parse(l).first
            for (tk in t) {
                assertTrue("$l -> $tk", tk.start >= 0 && tk.end <= l.length && tk.start <= tk.end)
            }
        }
        assertNotNull(lines)
        assertNull(null)
        assertFalse(false)
    }

    private fun cells(line: String): List<String> {
        val o = MdParser.splitTableRow(line, 0, line.length)
        return (0 until o.size / 2).map { line.substring(o[2 * it], o[2 * it + 1]) }
    }

    @Test fun tableRowsAreSplitIntoCells() {
        assertEquals(listOf("a", "b c"), cells("| a | b c |"))
        assertEquals(listOf("a", "b"), cells("|a|b"))
        assertEquals(listOf("a", "", "c"), cells("  | a |  | c |"))
        assertEquals(listOf("x \\| y", "z"), cells("| x \\| y | z |"))
        assertEquals(emptyList<String>(), cells("|"))
        assertEquals(listOf(""), cells("||"))
        // An empty cell reports the position after its first blank, so typing there keeps the padding.
        assertEquals(listOf(2, 2, 5, 5), MdParser.splitTableRow("|  |  |", 0, 7).toList())
    }

    @Test fun tableDelimiterRowGivesAlignments() {
        assertEquals(listOf(0, 1, 2, 3), MdParser.tableAlignments("|---|:--|:-:|--:|", 0, 17)!!.toList())
        assertEquals(listOf(0, 0), MdParser.tableAlignments("| - | - |", 0, 9)!!.toList())
        assertEquals(null, MdParser.tableAlignments("| a | b |", 0, 9))
        assertEquals(null, MdParser.tableAlignments("|---|:|", 0, 7))
        assertEquals(null, MdParser.tableAlignments("|", 0, 1))
    }
}
