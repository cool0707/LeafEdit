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

        // Cursor in a table row: that row is shown as source text, the rest of the table stays rendered.
        e.setSelection(sample.indexOf("Tap a cell"))
        idle()
        a.findViewById<ScrollView>(R.id.scroll).scrollTo(0, 100000)
        shot(a, "11_table_row_edit")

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
}
