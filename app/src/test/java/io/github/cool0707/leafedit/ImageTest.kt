package io.github.cool0707.leafedit

import android.app.Activity
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.DocumentsContract
import android.text.SpannableStringBuilder
import android.text.TextPaint
import android.util.Base64
import android.view.MotionEvent
import android.widget.FrameLayout
import io.github.cool0707.leafedit.md.MdImage
import io.github.cool0707.leafedit.md.MdImageLine
import io.github.cool0707.leafedit.md.MdStyler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h800dp-mdpi")
class ImageTest {
    private lateinit var v: EditorView
    private lateinit var dir: File
    private var reflows = 0
    private val actions = ArrayList<Int>()

    @Before fun setUp() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        v = EditorView(activity)
        v.setLineSpacing(0f, 1.25f)
        activity.setContentView(v, FrameLayout.LayoutParams(400, FrameLayout.LayoutParams.WRAP_CONTENT))
        v.listener = object : EditorView.Listener {
            override fun onTextEdited() = Unit
            override fun onOpenLink(url: String) = Unit
            override fun onZoom(deltaSp: Int) = Unit
            override fun onImagesReflow() { reflows++ }
            override fun onImageAction(state: Int) { actions.add(state) }
            override fun onTableCellEditing(active: Boolean) = Unit
        }
        dir = File(RuntimeEnvironment.getApplication().cacheDir, "imgtest")
        dir.deleteRecursively()
        File(dir, "notes/pics").mkdirs()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun png(w: Int, h: Int, color: Int): ByteArray {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        b.eraseColor(color)
        val out = ByteArrayOutputStream()
        b.compress(Bitmap.CompressFormat.PNG, 100, out)
        return out.toByteArray()
    }

    private fun lines() = v.text.getSpans(0, v.text.length, MdImageLine::class.java).sortedBy { v.text.getSpanStart(it) }

    /** Waits until background work has been applied and [done] holds. */
    private fun await(what: String, done: () -> Boolean) {
        repeat(200) {
            idle()
            if (done()) return
            Thread.sleep(10)
        }
        throw AssertionError("timed out: $what")
    }

    private fun draw(): Bitmap {
        idle()
        val bmp = Bitmap.createBitmap(v.width, v.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.WHITE)
        v.draw(Canvas(bmp))
        return bmp
    }

    // ---- layout of the picture area (no loader involved) ----

    private class FakeHost(var width: Int) : MdStyler.Host {
        val p = TextPaint().apply { textSize = 40f }
        val images = HashMap<String, MdImage>()
        override fun measurePaint(): TextPaint = p
        override fun tabWidthPx(): Float = 80f
        override fun densityPx(dp: Float): Float = dp * 2
        override fun textColor(): Int = Color.BLACK
        override fun lineSpacingMultiplier(): Float = 1.25f
        override fun tableWidthPx(): Int = width
        override fun image(spec: String): MdImage = images.getOrPut(spec) { MdImage(spec) }
        override fun imageStatus(state: Int): String = "status$state"
        override fun requestBitmap(image: MdImage, widthPx: Int) = Unit
        override fun accentInkAt(y: Int): Int = Color.GREEN
        override fun accentFillAt(y: Int): Int = Color.GREEN
    }

    private fun ready(host: FakeHost, spec: String, w: Int, h: Int) {
        val im = host.image(spec)
        im.state = MdImage.READY
        im.w = w
        im.h = h
        im.rev++
    }

    @Test fun picturesAreSizedInDensityPixelsAndShrinkToTheColumn() {
        val host = FakeHost(600)
        val s = MdStyler(host)
        s.mode = MdStyler.MODE_READING
        val text = SpannableStringBuilder("![a](small.png)\n![b](wide.png)\n![c|100](wide.png)\n![d](small.png) ![e](small.png)\n![f](missing.png)")
        s.styleAll(text, -1)
        val l = text.getSpans(0, text.length, MdImageLine::class.java).sortedBy { text.getSpanStart(it) }
        val gap = 14 // 0.35 em above, below and between
        val chip = l[4].areaHeight()
        assertTrue("placeholder is about one text line high: $chip", chip in 60..110)
        l[0].areaHeight()
        assertTrue(!l[0].stale())
        ready(host, "small.png", 100, 50)
        ready(host, "wide.png", 1000, 500)
        assertTrue(l[0].stale())
        // 100x50 at density 2 = 200x100.
        assertEquals(100 + 2 * gap, l[0].areaHeight())
        // 2000 px would not fit: 600x300.
        assertEquals(300 + 2 * gap, l[1].areaHeight())
        // Explicit width of 100 dp = 200x100.
        assertEquals(100 + 2 * gap, l[2].areaHeight())
        // Two pictures side by side (200 + gap + 200 <= 600) ...
        assertEquals(100 + 2 * gap, l[3].areaHeight())
        // ... and below each other once the column is too narrow.
        host.width = 300
        assertEquals(200 + 3 * gap, l[3].areaHeight())
        assertNotNull(l[3].imageAt(10f, gap + 5f, 0, 500))
        assertEquals(null, l[3].imageAt(250f, gap + 5f, 0, 500))
        assertEquals(chip, l[4].areaHeight())
    }

    // ---- loading ----

    @Test fun dataUriPictureIsMeasuredLaidOutAndDrawn() {
        val uri = "data:image/png;base64," + Base64.encodeToString(png(120, 60, Color.RED), Base64.NO_WRAP)
        v.images.configure(null, null, false)
        v.setViewMode(MdStyler.MODE_READING)
        v.setDocument("above\n![red]($uri)\nbelow", true)
        await("picture measured") { v.images.get(uri).state == MdImage.READY }
        val im = v.images.get(uri)
        assertEquals(120 to 60, im.w to im.h)
        await("line laid out again") { !lines().single().stale() }
        assertEquals(1, reflows)
        // The picture line is as high as the picture plus its margins, not a text line plus that.
        val line = v.layout.getLineForOffset(6)
        val h = v.layout.getLineBottom(line) - v.layout.getLineTop(line)
        assertTrue("line height $h", h in lines().single().areaHeight()..lines().single().areaHeight() + 2)

        draw() // asks for the pixels
        await("picture decoded") { im.bitmap != null }
        val shot = draw()
        val y = v.totalPaddingTop + v.layout.getLineTop(line) + h / 2
        assertEquals(Color.RED, shot.getPixel(v.totalPaddingLeft + 60, y))
        assertEquals(Color.WHITE, shot.getPixel(v.totalPaddingLeft + 200, y))
    }

    @Test fun pictureNextToAPlainFileIsFound() {
        File(dir, "notes/pics/b lue.png").writeBytes(png(40, 30, Color.BLUE))
        val doc = File(dir, "notes/n.md")
        v.images.configure(Uri.fromFile(doc), null, false)
        v.setDocument("![](pics/b%20lue.png)\n![](pics/none.png)\n![](https://example.com/x.png)\n", true, 30)
        await("pictures resolved") { lines().size == 3 && lines().none { it.stale() } && v.images.get("pics/none.png").state != MdImage.LOADING }
        assertEquals(MdImage.READY, v.images.get("pics/b%20lue.png").state)
        assertEquals(40, v.images.get("pics/b%20lue.png").w)
        assertEquals(MdImage.NOT_FOUND, v.images.get("pics/none.png").state)
        // Web pictures are not fetched unless that was switched on.
        assertEquals(MdImage.REMOTE_OFF, v.images.get("https://example.com/x.png").state)
    }

    @Test fun photoOrientationIsApplied() {
        val f = File(dir, "notes/photo.jpg")
        val b = Bitmap.createBitmap(80, 40, Bitmap.Config.ARGB_8888)
        b.eraseColor(Color.GRAY)
        f.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        // Taken with the camera turned by 90 degrees.
        android.media.ExifInterface(f.path).apply {
            setAttribute(android.media.ExifInterface.TAG_ORIENTATION, android.media.ExifInterface.ORIENTATION_ROTATE_90.toString())
            saveAttributes()
        }
        v.images.configure(Uri.fromFile(File(dir, "notes/n.md")), null, false)
        v.setDocument("![](photo.jpg)", true)
        await("picture measured") { v.images.get("photo.jpg").state != MdImage.LOADING }
        val im = v.images.get("photo.jpg")
        assertEquals(40 to 80, im.w to im.h)
        draw()
        await("picture decoded") { im.bitmap != null }
        assertEquals(40 to 80, im.bitmap!!.width to im.bitmap!!.height)
    }

    @Test fun unsavedDocumentsCannotResolveRelativePaths() {
        v.images.configure(null, null, false)
        v.setDocument("![](a.png)", true)
        idle()
        assertEquals(MdImage.UNSAVED, v.images.get("a.png").state)
    }

    // ---- documents and folders from a storage provider ----

    /** A minimal stand-in for the system's storage provider, serving the test directory. */
    class FakeDocs : ContentProvider() {
        override fun onCreate(): Boolean = true
        private fun file(id: String) = File(root, id.substringAfter(':'))
        /** Prefix of the ids of everything inside the folder [id] ("volume:" is the top folder). */
        private fun below(id: String) = if (id.endsWith(":")) id else "$id/"

        override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sort: String?): Cursor {
            val c = MatrixCursor(arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME))
            val seg = uri.pathSegments
            if (seg.size == 5 && seg[4] == "children") {
                queries++
                val id = seg[3]
                for (f in file(id).listFiles() ?: emptyArray()) c.addRow(arrayOf(below(id) + f.name, f.name))
            }
            return c
        }

        override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
            if (method != "android:findDocumentPath" || !supportsPaths) throw UnsupportedOperationException(method)
            val uri = extras!!.getParcelable<Uri>("uri")!!
            val tree = DocumentsContract.getTreeDocumentId(uri)
            val id = DocumentsContract.getDocumentId(uri)
            if (!id.startsWith(below(tree))) throw SecurityException("not below the tree")
            val path = ArrayList<String>()
            path.add(tree)
            var cur = tree
            for (part in id.substring(below(tree).length).split('/')) {
                cur = below(cur) + part
                path.add(cur)
            }
            return Bundle().apply { putParcelable("result", DocumentsContract.Path(null, path)) }
        }

        override fun getType(uri: Uri): String = "image/png"
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(file(DocumentsContract.getDocumentId(uri)), ParcelFileDescriptor.MODE_READ_ONLY)

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?): Int = 0

        companion object {
            lateinit var root: File
            var supportsPaths = true
            var queries = 0
        }
    }

    private val authority = "fake.documents"
    private fun docUri(id: String) = DocumentsContract.buildDocumentUri(authority, id)
    private fun grant(treeId: String): Uri {
        val tree = DocumentsContract.buildTreeDocumentUri(authority, treeId)
        RuntimeEnvironment.getApplication().contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return tree
    }

    private fun provider() {
        FakeDocs.root = dir
        FakeDocs.supportsPaths = true
        FakeDocs.queries = 0
        Robolectric.setupContentProvider(FakeDocs::class.java, authority)
        File(dir, "notes/pics/in pics.png").writeBytes(png(10, 20, Color.GREEN))
        File(dir, "notes/beside.png").writeBytes(png(30, 20, Color.GREEN))
        File(dir, "top.PNG").writeBytes(png(50, 20, Color.GREEN))
        File(dir, "notes/sub").mkdirs()
    }

    private fun widths(vararg specs: String) = specs.map { v.images.get(it).let { im -> if (im.state == MdImage.READY) im.w else -im.state } }

    private fun open(doc: Uri, base: Uri?, text: String) {
        v.images.configure(doc, base, false)
        v.images.reset()
        v.setDocument(text, true, text.length)
        await("pictures resolved") { lines().isNotEmpty() && lines().none { it.stale() } && lines().none { l -> v.text.getSpans(0, v.text.length, MdImageLine::class.java).isEmpty() } &&
            specsIn(text).none { v.images.get(it).state == MdImage.LOADING } }
    }

    private fun specsIn(text: String) = Regex("\\]\\(([^)]+)\\)|!\\[\\[([^\\]|]+)").findAll(text).map { it.groupValues[1].ifEmpty { it.groupValues[2] } }.toList()

    @Test fun withoutFolderAccessPicturesAskForIt() {
        provider()
        open(docUri("primary:notes/sub/n.md"), null, "![](../beside.png)\n")
        assertEquals(listOf(-MdImage.NO_ACCESS), widths("../beside.png"))
        assertEquals(0, FakeDocs.queries)

        // In reading mode a tap on the placeholder asks for access ...
        v.setViewMode(MdStyler.MODE_READING)
        idle()
        tap(v.totalPaddingLeft + 20f, v.totalPaddingTop + v.layout.getLineBottom(0) / 2f)
        assertEquals(listOf(MdImage.NO_ACCESS), actions)
        // ... while editing, the first tap only moves the cursor there.
        actions.clear()
        v.setViewMode(MdStyler.MODE_LIVE)
        v.setSelection(v.text.length)
        idle()
        tap(v.totalPaddingLeft + 20f, v.totalPaddingTop + v.layout.getLineBottom(0) / 2f)
        idle()
        assertEquals(emptyList<Int>(), actions)
        assertEquals(0, v.layout.getLineForOffset(v.selectionStart))
        tap(v.totalPaddingLeft + 20f, v.totalPaddingTop + v.layout.getLineBottom(0) - 20f)
        assertEquals(listOf(MdImage.NO_ACCESS), actions)
    }

    private fun tap(x: Float, y: Float) {
        val t = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(t, t + 30, MotionEvent.ACTION_UP, x, y, 0)
        v.dispatchTouchEvent(down)
        v.dispatchTouchEvent(up)
        down.recycle()
        up.recycle()
    }

    @Test fun grantedFolderResolvesRelativeAndVaultStylePaths() {
        provider()
        grant("primary:")
        val text = "![](../beside.png)\n![](../pics/in%20pics.png)\n![[top.png]]\n![[pics/in pics.png]]\n![](nope.png)\n![](../../../outside.png)\n"
        open(docUri("primary:notes/sub/n.md"), null, text)
        // Relative to the document; embeds by name are also found in the folders above it
        // (ignoring case, like the storage itself); nothing above the granted folder is reachable.
        assertEquals(
            listOf(30, 10, 50, 10, -MdImage.NOT_FOUND, -MdImage.NOT_FOUND),
            widths("../beside.png", "../pics/in%20pics.png", "top.png", "pics/in pics.png", "nope.png", "../../../outside.png"),
        )
        // Folders are listed once, however many pictures they hold.
        val listed = FakeDocs.queries
        assertTrue("listings: $listed", listed in 1..4)
    }

    @Test fun documentFromAFileManagerIsMatchedByItsPath() {
        provider()
        FakeDocs.supportsPaths = false
        grant("primary:notes")
        // What a file manager hands over: its own provider, with the storage path spelled out.
        val doc = Uri.parse("content://some.filemanager.provider/external/notes/sub/n.md")
        open(doc, null, "![](../beside.png)\n![](../pics/in%20pics.png)\n")
        assertEquals(listOf(30, 10), widths("../beside.png", "../pics/in%20pics.png"))
        // A folder that does not contain the document does not match ...
        open(Uri.parse("content://some.filemanager.provider/external/other/n.md"), null, "![](beside.png)\n")
        assertEquals(listOf(-MdImage.NO_ACCESS), widths("beside.png"))
        // ... unless the user picked it for this document.
        open(Uri.parse("content://media/external/file/42"), grant("primary:notes"), "![](beside.png)\n")
        assertEquals(listOf(30), widths("beside.png"))
    }
}
