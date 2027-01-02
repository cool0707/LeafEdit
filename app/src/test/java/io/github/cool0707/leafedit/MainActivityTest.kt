package io.github.cool0707.leafedit

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Looper
import android.view.View
import android.widget.ImageButton
import android.widget.ScrollView
import android.widget.TextView
import io.github.cool0707.leafedit.md.MdActions
import io.github.cool0707.leafedit.md.MdImage
import io.github.cool0707.leafedit.md.MdImageLine
import io.github.cool0707.leafedit.md.MdStyler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowPopupMenu
import java.io.File
import java.io.FileOutputStream

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-420dpi")
class MainActivityTest {
    private val sample = """
        # LeafEdit

        A light text and **Markdown** editor. Syntax is *hidden* until the cursor enters a line, ~~like~~ just like ==Obsidian==.

        ## Lists
        - plain item with `inline code`
        - a rather long item that has to wrap onto a second line so the hanging indent can be checked
        	- nested item
        - [ ] open task
        - [x] finished task
        1. first
        2. second

        > A block quote with a [link](https://example.com)
        > > and a nested one

        ```kotlin
        fun main() = println("**not bold**")
        ```

        | Feature | Notes | Done |
        |---------|-------|:----:|
        | Tables | Rendered with **inline** `styles`; long cells wrap inside their column | yes |
        | Editing | Tap a cell to edit that row as text | yes |

        ---
        Tags like #idea and [[wiki links]] are coloured. 日本語の**太字**もOK。
    """.trimIndent() + "\n"

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** Waits for background file I/O to be delivered to the main thread. */
    private fun settle(a: Activity) {
        repeat(40) {
            idle()
            if (a.findViewById<View>(R.id.progress).visibility != View.VISIBLE) {
                idle()
                return
            }
            Thread.sleep(25)
        }
    }

    private fun launch(intent: Intent? = null): ActivityController<MainActivity> {
        val c = if (intent != null) Robolectric.buildActivity(MainActivity::class.java, intent) else Robolectric.buildActivity(MainActivity::class.java)
        c.setup()
        settle(c.get())
        return c
    }

    private fun file(name: String, content: String): File {
        val f = File(RuntimeEnvironment.getApplication().cacheDir, name)
        f.writeText(content)
        return f
    }

    private fun viewIntent(f: File) = Intent(Intent.ACTION_VIEW, Uri.fromFile(f))
        .setClass(RuntimeEnvironment.getApplication(), MainActivity::class.java)

    private fun shot(a: Activity, name: String) {
        idle()
        val decor = a.window.decorView
        val bmp = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        decor.draw(Canvas(bmp))
        val dir = File(System.getProperty("leafedit.shots") ?: "build/screenshots")
        dir.mkdirs()
        FileOutputStream(File(dir, "$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** Picks a view from the menu behind the mode button in the top bar. */
    private fun pickMode(a: Activity, id: Int) {
        a.findViewById<ImageButton>(R.id.btnMode).performClick()
        idle()
        ShadowPopupMenu.getLatestPopupMenu().menu.performIdentifierAction(id, 0)
        idle()
    }

    private fun editor(a: Activity) = a.findViewById<EditorView>(R.id.editor)
    private fun title(a: Activity) = a.findViewById<TextView>(R.id.title).text.toString()

    @Test fun startsWithAnEmptyUntitledDocument() {
        val a = launch().get()
        assertEquals("", editor(a).text.toString())
        assertEquals("Untitled", title(a))
        assertEquals(View.GONE, a.findViewById<View>(R.id.btnMode).visibility)
        shot(a, "01_empty")
    }

    @Test fun opensMarkdownFromViewIntent() {
        val f = file("notes.md", sample)
        val a = launch(viewIntent(f)).get()
        val e = editor(a)
        assertEquals(sample, e.text.toString())
        assertTrue(e.markdown)
        assertEquals("notes.md", title(a))
        assertEquals(View.VISIBLE, a.findViewById<View>(R.id.btnMode).visibility)
        assertEquals(View.VISIBLE, a.findViewById<View>(R.id.formatBar).visibility)
        shot(a, "02_markdown_live")

        e.setSelection(sample.indexOf("finished"))
        idle()
        shot(a, "03_cursor_on_task")

        // Cursor in a table cell: the table stays rendered, the cell is edited in a field of its own,
        // and the format bar offers the table commands in place of the block buttons.
        assertEquals(View.GONE, a.findViewById<View>(R.id.fmtTableGroup).visibility)
        e.setSelection(sample.indexOf("Tap a cell") + 3)
        idle()
        a.findViewById<ScrollView>(R.id.scroll).scrollTo(0, 100000)
        idle()
        assertTrue(e.editingCell)
        assertEquals(View.VISIBLE, a.findViewById<View>(R.id.fmtTableGroup).visibility)
        assertEquals(View.GONE, a.findViewById<View>(R.id.fmtHeading).visibility)
        assertEquals(View.VISIBLE, a.findViewById<View>(R.id.fmtBold).visibility)
        val cell = (e.parent as android.view.ViewGroup).getChildAt(1) as android.widget.EditText
        assertEquals("Tap a cell to edit that row as text", cell.text.toString())
        assertEquals(3, cell.selectionStart)
        shot(a, "11_table_cell_edit")
        // A table command from the bar: a column to the right of this one.
        a.findViewById<View>(R.id.tblColRight).performClick()
        idle()
        assertTrue(e.text.toString().contains("| Editing | Tap a cell to edit that row as text |  | yes |"))
        assertTrue(e.text.toString().contains("| Feature | Notes |  | Done |"))
        assertEquals("", cell.text.toString())
        assertTrue(e.editingCell)
        shot(a, "16_table_column_added")
        assertTrue(e.performUndo())
        idle()
        assertEquals(sample, e.text.toString())
        e.setSelection(sample.indexOf("finished"))
        idle()
        assertFalse(e.editingCell)
        assertEquals(View.GONE, a.findViewById<View>(R.id.fmtTableGroup).visibility)
        assertEquals(View.VISIBLE, a.findViewById<View>(R.id.fmtHeading).visibility)

        pickMode(a, R.id.modeReading)
        assertTrue(e.readOnly)
        assertEquals(View.GONE, a.findViewById<View>(R.id.formatBar).visibility)
        shot(a, "04_reading")
        pickMode(a, R.id.modeSource)
        assertFalse(e.readOnly)
        assertEquals(MdStyler.MODE_SOURCE, e.styler.mode)
        assertEquals(View.VISIBLE, a.findViewById<View>(R.id.formatBar).visibility)
        shot(a, "10_source")
        pickMode(a, R.id.modeLive)
        assertEquals(MdStyler.MODE_LIVE, e.styler.mode)
    }

    @Test fun opensPlainTextWithCrLfAndSavesItBack() {
        val f = file("plain.txt", "one\r\ntwo\ttabbed\r\n")
        val a = launch(viewIntent(f)).get()
        val e = editor(a)
        assertEquals("one\ntwo\ttabbed\n", e.text.toString())
        assertFalse(e.markdown)
        e.text.append("three")
        idle()
        assertEquals("plain.txt •", title(a))
        assertTrue(a.onKeyShortcut(android.view.KeyEvent.KEYCODE_S, android.view.KeyEvent(0, 0, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_S, 0, android.view.KeyEvent.META_CTRL_ON)))
        settle(a)
        assertEquals("one\r\ntwo\ttabbed\r\nthree", f.readText())
        assertEquals("plain.txt", title(a))
        shot(a, "05_plain")
    }

    @Test fun findAndReplace() {
        val f = file("find.md", "alpha beta\nAlpha gamma\nbeta alpha\n")
        val a = launch(viewIntent(f)).get()
        assertTrue(a.onKeyShortcut(android.view.KeyEvent.KEYCODE_F, android.view.KeyEvent(0, 0, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_F, 0, android.view.KeyEvent.META_CTRL_ON)))
        idle()
        val bar = a.findViewById<View>(R.id.findBar)
        assertEquals(View.VISIBLE, bar.visibility)
        bar.findViewById<TextView>(R.id.findQuery).text = "alpha"
        idle()
        assertEquals("1/3", bar.findViewById<TextView>(R.id.findCount).text.toString())
        bar.findViewById<View>(R.id.findNext).performClick()
        assertEquals("2/3", bar.findViewById<TextView>(R.id.findCount).text.toString())
        bar.findViewById<View>(R.id.findExpand).performClick()
        shot(a, "06_find")
        bar.findViewById<TextView>(R.id.replaceText).text = "X"
        bar.findViewById<View>(R.id.replaceAll).performClick()
        idle()
        Thread.sleep(200)
        idle()
        assertEquals("X beta\nX gamma\nbeta X\n", editor(a).text.toString())
        assertTrue(editor(a).performUndo())
        assertEquals("alpha beta\nAlpha gamma\nbeta alpha\n", editor(a).text.toString())
        bar.findViewById<View>(R.id.findClose).performClick()
        assertEquals(View.GONE, bar.visibility)
    }

    @Test fun filePanelListsRecentFiles() {
        val f = file("recent.md", "# r\n")
        val a = launch(viewIntent(f)).get()
        a.findViewById<View>(R.id.btnFiles).performClick()
        idle()
        Thread.sleep(250)
        idle()
        val panel = a.findViewById<View>(R.id.filePanel)
        assertEquals(View.VISIBLE, panel.visibility)
        val list = panel.findViewById<android.widget.ListView>(R.id.recentList)
        assertEquals(1, list.adapter.count)
        shot(a, "07_panel")

        // The line under the top bar and the panel header show the window's gradient where they are.
        val bmp = capture(a)
        val start = a.getColor(R.color.accent_start)
        val end = a.getColor(R.color.accent_end)
        val h = a.window.decorView.height.toFloat()
        val loc = IntArray(2)
        val title = panel.findViewById<View>(R.id.panelTitle)
        title.getLocationInWindow(loc)
        val x = loc[0] + title.width - 4
        near(mix(start, end, (loc[1] + 2) / h), bmp.getPixel(x, loc[1] + 2), "panel header top")
        near(mix(start, end, (loc[1] + title.height - 2) / h), bmp.getPixel(x, loc[1] + title.height - 2), "panel header bottom")
        // The band at the left edge runs down the whole window, from yellow-green to green.
        val band = panel.findViewById<View>(R.id.panelBand)
        band.getLocationInWindow(loc)
        assertEquals(0, loc[0])
        assertEquals(0, loc[1])
        assertEquals(a.window.decorView.height, band.height)
        val bx = band.width / 2
        for (by in intArrayOf(3, band.height / 2, band.height - 3)) {
            near(mix(start, end, by / h), bmp.getPixel(bx, by), "band at $by")
        }
        near(start, bmp.getPixel(bx, 0), "band top")
        near(end, bmp.getPixel(bx, band.height - 1), "band bottom")
        hidePanelForTest(a)
        val line = a.findViewById<View>(R.id.topLine)
        line.getLocationInWindow(loc)
        val lineShot = capture(a)
        for (lx in intArrayOf(4, line.width / 2, line.width - 4)) {
            near(mix(start, end, (loc[1] + line.height / 2) / h), lineShot.getPixel(loc[0] + lx, loc[1] + line.height / 2), "top line at $lx")
        }
        panel.findViewById<View>(R.id.panelNewMd).performClick()
        idle()
        Thread.sleep(250)
        idle()
        assertEquals(View.GONE, panel.visibility)
        assertEquals("", editor(a).text.toString())
        assertTrue(editor(a).markdown)
    }

    @Test fun textSurvivesRotationFoldAndRecreation() {
        val f = file("state.md", sample.repeat(6))
        val c = launch(viewIntent(f))
        var a = c.get()
        var e = editor(a)
        val pos = sample.length * 3 + sample.indexOf("## Lists") + 3
        e.setSelection(pos)
        e.text.insert(pos, "EDIT")
        idle()
        val expected = e.text.toString()
        val scroll = a.findViewById<ScrollView>(R.id.scroll)
        val line = e.layout.getLineForOffset(pos)
        scroll.scrollTo(0, e.layout.getLineTop(line) + e.totalPaddingTop)
        idle()
        val topBefore = e.layout.getLineStart(e.layout.getLineForVertical(scroll.scrollY - e.totalPaddingTop))

        // Unfold / rotate: handled in place (declared in configChanges), nothing is reloaded.
        RuntimeEnvironment.setQualifiers("w841dp-h701dp-420dpi")
        val wide = Configuration(a.resources.configuration)
        c.configurationChange(wide)
        idle()
        assertTrue(a === c.get())
        assertEquals(expected, e.text.toString())
        assertEquals(pos + 4, e.selectionStart)
        val topAfter = e.layout.getLineStart(e.layout.getLineForVertical(scroll.scrollY - e.totalPaddingTop))
        assertEquals(topBefore, topAfter)
        shot(a, "08_unfolded")

        // Full re-creation (e.g. dark mode or display density change): everything is carried over.
        c.recreate()
        a = c.get()
        e = editor(a)
        settle(a)
        assertEquals(expected, e.text.toString())
        assertEquals(pos + 4, e.selectionStart)
        assertEquals("state.md •", title(a))
        assertTrue(e.undo.canUndo)
        assertTrue(e.performUndo())
        assertEquals(sample.repeat(6), e.text.toString())
    }

    @Test fun unsavedDraftSurvivesProcessDeath() {
        val f = file("draft.md", "saved text\n")
        val c = launch(viewIntent(f))
        val e = editor(c.get())
        e.text.append("unsaved words")
        e.setSelection(5)
        idle()
        c.pause().stop()
        // A brand new activity, as after the process was killed and the app relaunched from the launcher
        val a2 = launch().get()
        assertEquals("saved text\nunsaved words", editor(a2).text.toString())
        assertEquals("draft.md •", title(a2))
        assertEquals(5, editor(a2).selectionStart)
        assertEquals("saved text\n", f.readText())
    }

    @Test fun darkThemeAndToolbarActions() {
        RuntimeEnvironment.setQualifiers("+night")
        val f = file("dark.md", sample)
        val a = launch(viewIntent(f)).get()
        val e = editor(a)
        e.setSelection(0, 0)
        MdActions.toggleBullet(e)
        idle()
        assertTrue(e.text.startsWith("- # LeafEdit"))
        assertTrue(e.performUndo())
        shot(a, "09_dark")
    }

    private fun leafPicture(to: File) {
        val b = Bitmap.createBitmap(480, 270, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        p.shader = android.graphics.LinearGradient(0f, 0f, 480f, 270f, 0xFF2E7D32.toInt(), 0xFFC5E1A5.toInt(), android.graphics.Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, 480f, 270f, p)
        p.shader = null
        p.color = 0xFFFFF59D.toInt()
        c.drawCircle(380f, 80f, 45f, p)
        p.color = 0xFF1B5E20.toInt()
        c.drawOval(120f, 90f, 330f, 210f, p)
        to.parentFile!!.mkdirs()
        FileOutputStream(to).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun pictureLines(e: EditorView) = e.text.getSpans(0, e.text.length, MdImageLine::class.java)

    /** Waits until every picture is measured, laid out and (after a first drawing pass) decoded. */
    private fun awaitPictures(a: Activity, spec: String) {
        val e = editor(a)
        repeat(300) {
            idle()
            val im = e.images.get(spec)
            if (im.state != MdImage.LOADING && pictureLines(e).none { it.stale() }) {
                if (im.bitmap != null) return
                val decor = a.window.decorView
                decor.draw(Canvas(Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)))
            }
            Thread.sleep(10)
        }
        throw AssertionError("pictures did not load")
    }

    @Test fun showsEmbeddedPictures() {
        val dir = RuntimeEnvironment.getApplication().cacheDir
        leafPicture(File(dir, "img/leaf.png"))
        val text = """
            # Pictures

            A picture on a line of its own takes the place of that line:

            ![A leaf](img/leaf.png)

            With text around it ![small|48](img/leaf.png) it goes below the line.

            - ![in a list|96](img/leaf.png)

            > ![[img/leaf.png|120]] ![[img/leaf.png|60]]

            ![Missing file](img/nothing.png)
            ![Photo](https://example.com/photo.jpg)

            The end.
        """.trimIndent() + "\n"
        val a = launch(viewIntent(file("pictures.md", text))).get()
        val e = editor(a)
        awaitPictures(a, "img/leaf.png")
        assertEquals(480 to 270, e.images.get("img/leaf.png").let { it.w to it.h })
        assertEquals(MdImage.NOT_FOUND, e.images.get("img/nothing.png").state)
        assertEquals(MdImage.REMOTE_OFF, e.images.get("https://example.com/photo.jpg").state)
        assertEquals(6, pictureLines(e).size)
        shot(a, "12_pictures")

        // Editing the picture's line: its source appears, the picture stays.
        val h = e.layout.height
        e.setSelection(text.indexOf("A leaf"))
        idle()
        assertTrue(e.layout.height > h)
        shot(a, "13_picture_line_edit")

        pickMode(a, R.id.modeReading)
        a.findViewById<ScrollView>(R.id.scroll).scrollTo(0, 100000)
        awaitPictures(a, "img/leaf.png")
        shot(a, "14_pictures_reading")
        pickMode(a, R.id.modeSource)
        assertEquals(0, pictureLines(e).size)
    }

    @Test fun pictureSettings() {
        val f = file("settings.md", "![](a.png)\n")
        val a = launch(viewIntent(f)).get()
        val e = editor(a)
        val prefs = a.getSharedPreferences("leafedit", Activity.MODE_PRIVATE)

        // Web pictures are off until the user agrees to load them.
        assertEquals(MdImage.REMOTE_OFF, e.images.get("https://example.com/a.png").state)
        a.onImageAction(MdImage.REMOTE_OFF)
        idle()
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertTrue(prefs.getBoolean("remote_images", false))
        assertEquals(MdImage.LOADING, e.images.get("https://example.com/a.png").state)

        // Asking for folder access goes through the system's folder picker; the grant is kept
        // and remembered for this document.
        a.onImageAction(MdImage.NO_ACCESS)
        idle()
        ShadowAlertDialog.getLatestAlertDialog().getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        val started = shadowOf(a).nextStartedActivityForResult
        assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, started.intent.action)
        val tree = android.provider.DocumentsContract.buildTreeDocumentUri("com.android.externalstorage.documents", "primary:Notes")
        shadowOf(a).receiveResult(started.intent, Activity.RESULT_OK, Intent().setData(tree))
        idle()
        assertTrue(a.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission })
        assertTrue(prefs.getString("recents", "")!!.contains("primary%3ANotes"))
        assertEquals("![](a.png)\n", e.text.toString())
    }

    private fun near(expected: Int, actual: Int, what: String) {
        val d = maxOf(
            Math.abs(android.graphics.Color.red(expected) - android.graphics.Color.red(actual)),
            Math.abs(android.graphics.Color.green(expected) - android.graphics.Color.green(actual)),
            Math.abs(android.graphics.Color.blue(expected) - android.graphics.Color.blue(actual)),
        )
        assertTrue("$what: expected #${Integer.toHexString(expected)}, was #${Integer.toHexString(actual)}", d <= 6)
    }

    private fun mix(a: Int, b: Int, f: Float) = android.graphics.Color.rgb(
        Math.round(android.graphics.Color.red(a) + (android.graphics.Color.red(b) - android.graphics.Color.red(a)) * f),
        Math.round(android.graphics.Color.green(a) + (android.graphics.Color.green(b) - android.graphics.Color.green(a)) * f),
        Math.round(android.graphics.Color.blue(a) + (android.graphics.Color.blue(b) - android.graphics.Color.blue(a)) * f),
    )

    /** Colour and window position of the middle of the checked box on the given text line. */
    private fun boxAt(a: Activity, bmp: Bitmap, line: Int): Pair<Int, Int> {
        val e = editor(a)
        val loc = IntArray(2)
        e.getLocationInWindow(loc)
        val l = e.layout
        val x = loc[0] + e.totalPaddingLeft + l.getPrimaryHorizontal(l.getLineStart(line)).toInt() + (e.textSize * 0.2f).toInt()
        val y = loc[1] + e.totalPaddingTop + l.getLineBaseline(line) + ((e.paint.ascent() + e.paint.descent()) / 2f).toInt()
        return bmp.getPixel(x, y + (e.textSize * 0.3f).toInt()) to y
    }

    private fun capture(a: Activity): Bitmap {
        idle()
        val decor = a.window.decorView
        val bmp = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        decor.draw(Canvas(bmp))
        return bmp
    }

    @Test fun accentColourFollowsThePositionOnScreen() {
        val text = (1..80).joinToString("\n") { "- [x] done $it #tag" } + "\n"
        val a = launch(viewIntent(file("accent.md", text))).get()
        val e = editor(a)
        val scroll = a.findViewById<ScrollView>(R.id.scroll)
        e.setSelection(text.length)
        idle()
        scroll.scrollTo(0, 0)
        val start = a.getColor(R.color.accent_start)
        val end = a.getColor(R.color.accent_end)
        val h = a.window.decorView.height

        var bmp = capture(a)
        val (topColor, topY) = boxAt(a, bmp, 0)
        val (lowColor, lowY) = boxAt(a, bmp, 20)
        assertTrue(lowY > topY + h / 3 && lowY < h)
        // Yellow-green at the top of the window, green at the bottom, in between by position.
        near(mix(start, end, topY.toFloat() / h), topColor, "top box")
        near(mix(start, end, lowY.toFloat() / h), lowColor, "lower box")
        assertTrue(android.graphics.Color.red(topColor) > android.graphics.Color.red(lowColor) + 40)
        shot(a, "15_accent_by_position")

        // After scrolling, the box that was low on screen is near the top and has the colour of that place.
        scroll.scrollTo(0, e.layout.getLineTop(19))
        bmp = capture(a)
        val (movedColor, movedY) = boxAt(a, bmp, 20)
        assertTrue(movedY < topY + h / 6)
        near(mix(start, end, movedY.toFloat() / h), movedColor, "moved box")
        assertTrue(android.graphics.Color.red(movedColor) > android.graphics.Color.red(lowColor) + 40)
    }

    private fun hidePanelForTest(a: Activity) {
        a.findViewById<View>(R.id.panelScrim).performClick()
        idle()
        Thread.sleep(250)
        idle()
    }

    /** A finger going down and up again at a point of the window. */
    private fun tap(a: Activity, x: Float, y: Float) {
        val t = android.os.SystemClock.uptimeMillis()
        val decor = a.window.decorView
        val down = android.view.MotionEvent.obtain(t, t, android.view.MotionEvent.ACTION_DOWN, x, y, 0)
        decor.dispatchTouchEvent(down)
        down.recycle()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(60))
        val up = android.view.MotionEvent.obtain(t, t + 60, android.view.MotionEvent.ACTION_UP, x, y, 0)
        decor.dispatchTouchEvent(up)
        up.recycle()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(600))
    }

    @Test fun tappingARecentFileOpensIt() {
        val first = file("first.md", "# first\n")
        val second = file("second.txt", "second\n")
        val c = launch(viewIntent(first))
        val a = c.get()
        c.newIntent(viewIntent(second))
        settle(a)
        assertEquals("second\n", editor(a).text.toString())

        a.findViewById<View>(R.id.btnFiles).performClick()
        idle()
        Thread.sleep(250)
        idle()
        val list = a.findViewById<android.widget.ListView>(R.id.recentList)
        assertEquals(2, list.adapter.count)
        // The row of the file that is not open: the older one, second in the list.
        val row = list.getChildAt(1)
        assertEquals("first.md", row.findViewById<TextView>(R.id.recentName).text.toString())
        val loc = IntArray(2)
        row.getLocationInWindow(loc)
        tap(a, loc[0] + row.width * 0.3f, loc[1] + row.height / 2f)
        settle(a)
        assertEquals("# first\n", editor(a).text.toString())
        assertEquals("first.md", title(a))
        assertEquals(View.GONE, a.findViewById<View>(R.id.filePanel).visibility)

        // The button at the end of a row still only takes the file off the list.
        a.findViewById<View>(R.id.btnFiles).performClick()
        idle()
        Thread.sleep(250)
        idle()
        val other = list.getChildAt(1)
        assertEquals("second.txt", other.findViewById<TextView>(R.id.recentName).text.toString())
        val remove = other.findViewById<View>(R.id.recentRemove)
        remove.getLocationInWindow(loc)
        tap(a, loc[0] + remove.width / 2f, loc[1] + remove.height / 2f)
        settle(a)
        assertEquals(1, list.adapter.count)
        assertEquals("# first\n", editor(a).text.toString())
        assertEquals(View.VISIBLE, a.findViewById<View>(R.id.filePanel).visibility)
    }
}
