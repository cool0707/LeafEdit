package io.github.cool0707.leafedit

import android.annotation.TargetApi
import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.util.Base64
import android.util.LruCache
import io.github.cool0707.leafedit.md.MdImage
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Finds, measures and decodes the pictures a Markdown document embeds. Everything slow runs on
 * background threads that are only started once a document actually contains a picture; results
 * are applied to the [MdImage] objects on the UI thread.
 *
 * Where a picture comes from:
 * - a relative path: looked up next to the document, through a folder the user gave the app read
 *   access to (a document opened through the system picker is readable on its own, the files
 *   around it are not);
 * - `https://`: downloaded into the cache directory, only while [remoteEnabled] is on;
 * - `data:` and `content://` sources: read directly.
 */
class ImageLoader(context: Context, private val client: Client) {

    interface Client {
        /**
         * Pictures changed. With [layout] their state or size changed, so the lines showing them
         * need to be laid out again; without, only pixels arrived and a redraw is enough.
         */
        fun onImagesChanged(layout: Boolean)

        /** Whether the text still embeds [image]. */
        fun isImageUsed(image: MdImage): Boolean
    }

    private val app = context.applicationContext
    private val cr: ContentResolver = app.contentResolver
    private val ui = Handler(Looper.getMainLooper())
    private val images = HashMap<String, MdImage>()

    @Volatile private var gen = 0
    @Volatile private var closed = false
    private var docUri: Uri? = null
    private var extraBase: Uri? = null
    private var remoteEnabled = false
    private var notifyPosted = false
    private var local: ExecutorService? = null
    private var net: ExecutorService? = null

    /** Decoded pictures, bounded by memory; the pictures themselves ([MdImage]) are kept. */
    private val cache = object : LruCache<MdImage, Bitmap>(
        ((Runtime.getRuntime().maxMemory() / 4).coerceIn(32L shl 20, 128L shl 20) / 1024).toInt(),
    ) {
        override fun sizeOf(key: MdImage, value: Bitmap): Int = value.allocationByteCount / 1024 + 1
        override fun entryRemoved(evicted: Boolean, key: MdImage, oldValue: Bitmap, newValue: Bitmap?) {
            // Not recycled: it may be on its way to the screen. The next draw asks for it again.
            if (key.bitmap === oldValue && newValue == null) key.bitmap = null
        }
    }

    // Only touched on the "local" worker thread.
    private var workGen = -1
    private var workRoots: List<Root> = emptyList()
    private val workChildren = HashMap<String, HashMap<String, String>>()

    /** A folder pictures are looked up in: [chain] are the document ids from the tree's root down to it. */
    private class Root(val tree: Uri, val chain: List<String>)

    /**
     * Sets where pictures are looked up: the document's own location, a folder the user picked for
     * it explicitly (tried last), and whether web pictures are loaded. Returns true when something
     * changed; every picture is then forgotten and the caller has to style the text again.
     */
    fun configure(doc: Uri?, base: Uri?, remote: Boolean): Boolean {
        if (doc == docUri && base == extraBase && remote == remoteEnabled) return false
        docUri = doc
        extraBase = base
        remoteEnabled = remote
        reset()
        return true
    }

    /** Forgets every picture (e.g. after access to another folder was granted). */
    fun reset() {
        gen++
        for (im in images.values) im.bitmap = null
        images.clear()
        cache.evictAll()
    }

    fun close() {
        closed = true
        ui.removeCallbacksAndMessages(null)
        local?.shutdownNow()
        net?.shutdownNow()
        reset()
    }

    /** The picture for an embed source, created (and its loading started) on first use. */
    fun get(spec: String): MdImage {
        images[spec]?.let { return it }
        val im = MdImage(spec)
        images[spec] = im
        val g = gen
        when {
            spec.isEmpty() || closed -> im.state = MdImage.FAILED
            isRemote(spec) ->
                if (!remoteEnabled) {
                    im.state = MdImage.REMOTE_OFF
                } else {
                    // Not right away: while a URL is being typed every prefix of it passes through here.
                    ui.postDelayed({
                        if (g == gen && !closed) {
                            if (client.isImageUsed(im)) net().execute { loadRemote(g, im) } else images.remove(spec)
                        }
                    }, REMOTE_DELAY_MS)
                }
            !hasScheme(spec) && docUri == null -> im.state = MdImage.UNSAVED
            else -> {
                val doc = docUri
                val base = extraBase
                local().execute { loadLocal(g, im, doc, base) }
            }
        }
        return im
    }

    /** Decodes [im] for a display width of [widthPx] unless that is already there or under way. */
    fun requestBitmap(im: MdImage, widthPx: Int) {
        val src = im.source
        if (closed || im.state != MdImage.READY || src == null) return
        if (im.bitmap != null && widthPx <= im.wanted) return
        if (widthPx > im.wanted) im.wanted = widthPx
        if (im.decoding) return
        im.decoding = true
        val g = gen
        val want = im.wanted
        val w = im.w
        val h = im.h
        local().execute {
            var bmp: Bitmap? = null
            if (g == gen) {
                try {
                    bmp = decode(src, w, h, want)
                } catch (_: Exception) {
                } catch (_: OutOfMemoryError) {
                }
            }
            ui.post {
                im.decoding = false
                if (g != gen || closed) return@post
                if (bmp != null) {
                    im.bitmap = bmp
                    cache.put(im, bmp)
                    client.onImagesChanged(false)
                } else {
                    apply(im, MdImage.FAILED, null, 0, 0)
                }
            }
        }
    }

    private fun local(): ExecutorService = local ?: Executors.newSingleThreadExecutor().also { local = it }
    private fun net(): ExecutorService = net ?: Executors.newFixedThreadPool(2).also { net = it }

    private fun post(g: Int, im: MdImage, state: Int, source: Any?, w: Int, h: Int) {
        ui.post { if (g == gen && !closed) apply(im, state, source, w, h) }
    }

    private fun apply(im: MdImage, state: Int, source: Any?, w: Int, h: Int) {
        im.state = state
        im.source = source
        im.w = w
        im.h = h
        im.rev++
        if (!notifyPosted) {
            // One notification for everything that is already waiting in the queue.
            notifyPosted = true
            ui.post {
                notifyPosted = false
                if (!closed) client.onImagesChanged(true)
            }
        }
    }

    // ---- local pictures (worker thread) ----

    private fun loadLocal(g: Int, im: MdImage, doc: Uri?, base: Uri?) {
        if (g != gen) return
        val spec = im.spec
        var state = MdImage.FAILED
        var src: Any? = null
        var size: IntArray? = null
        try {
            if (spec.startsWith("data:", ignoreCase = true)) {
                val comma = spec.indexOf(',')
                if (comma > 0 && spec.length <= MAX_DATA_CHARS && spec.substring(0, comma).endsWith(";base64", ignoreCase = true)) {
                    src = Base64.decode(spec.substring(comma + 1), Base64.DEFAULT)
                }
            } else if (hasScheme(spec)) {
                if (spec.startsWith("content://")) src = Uri.parse(spec)
            } else if (doc != null && doc.scheme == "file") {
                // A plain file: its neighbours are readable the same way it is.
                src = File(doc.path ?: "").parentFile?.let { neighbour(it, spec) }
                if (src == null) state = MdImage.NOT_FOUND
            } else if (doc != null) {
                if (workGen != g) {
                    workGen = g
                    workChildren.clear()
                    workRoots = findRoots(doc, base)
                }
                if (workRoots.isEmpty()) {
                    state = MdImage.NO_ACCESS
                } else {
                    src = find(workRoots, spec)
                    if (src == null) state = MdImage.NOT_FOUND
                }
            }
            if (src != null) {
                size = probe(src)
                if (size != null) state = MdImage.READY
            }
        } catch (_: Exception) {
        } catch (_: OutOfMemoryError) {
        }
        if (size != null) post(g, im, state, src, size[0], size[1]) else post(g, im, state, null, 0, 0)
    }

    private fun neighbour(dir: File, spec: String): File? {
        val decoded = Uri.decode(spec)
        for (c in if (decoded == spec) arrayOf(spec) else arrayOf(decoded, spec)) {
            val f = File(dir, c.replace('\\', '/'))
            if (f.isFile && f.canRead()) return f
        }
        return null
    }

    /** The folders to resolve relative paths against, most specific first. */
    private fun findRoots(doc: Uri, base: Uri?): List<Root> {
        val trees = ArrayList<Uri>()
        for (p in cr.persistedUriPermissions) {
            if (p.isReadPermission && DocumentsContract.isTreeUri(p.uri)) trees.add(p.uri)
        }
        // Deepest folders first, so the closest grant wins.
        trees.sortByDescending { DocumentsContract.getTreeDocumentId(it).length }
        val out = ArrayList<Root>(2)
        var found: Root? = null
        // 1. The document comes from the same provider as a granted folder: ask the provider.
        val id = if (doc.scheme == "content" && doc.pathSegments.let { it.size == 2 && it[0] == "document" }) doc.pathSegments[1] else null
        if (id != null) {
            for (t in trees) {
                if (t.authority != doc.authority) continue
                try {
                    val path = DocumentsContract.findDocumentPath(cr, DocumentsContract.buildDocumentUriUsingTree(t, id))?.path
                    if (path != null && path.size >= 2) {
                        found = Root(t, ArrayList(path.subList(0, path.size - 1)))
                        break
                    }
                } catch (_: Exception) {
                    // Not below this folder, or the provider cannot tell.
                }
            }
        }
        // 2. The document was handed over by a file manager: such URIs usually spell out the
        //    file's path, which can be matched against the path of a granted storage folder.
        if (found == null) {
            val s = Uri.decode(doc.toString())
            for (t in trees) {
                val rootId = DocumentsContract.getTreeDocumentId(t)
                val p = rootId.substringAfter(':', "").trim('/')
                if (p.isEmpty()) continue
                var k = s.indexOf("$p/")
                while (k > 0 && s[k - 1] != '/' && s[k - 1] != ':') k = s.indexOf("$p/", k + 1)
                if (k <= 0) continue
                val dirs = s.substring(k + p.length + 1).split('/').filter { it.isNotEmpty() }.dropLast(1)
                val chain = ArrayList<String>()
                chain.add(rootId)
                var ok = true
                for (d in dirs) {
                    val c = child(t, chain[chain.size - 1], d)
                    if (c == null) { ok = false; break }
                    chain.add(c)
                }
                if (ok) {
                    found = Root(t, chain)
                    break
                }
            }
        }
        if (found != null) out.add(found)
        // 3. The folder the user picked for this very document.
        if (base != null && trees.contains(base) && found?.tree != base) {
            out.add(Root(base, listOf(DocumentsContract.getTreeDocumentId(base))))
        }
        return out
    }

    /**
     * Resolves a relative path: against the document's folder, then (the way note apps address
     * attachments from the top of a folder tree) against each folder above it.
     */
    private fun find(roots: List<Root>, spec: String): Uri? {
        val decoded = Uri.decode(spec)
        val candidates = if (decoded == spec) arrayOf(spec) else arrayOf(decoded, spec)
        for (c in candidates) {
            val segs = c.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
            if (segs.isEmpty()) continue
            for (root in roots) {
                var depth = root.chain.size
                while (depth >= 1) {
                    val id = walk(root.tree, root.chain.subList(0, depth), segs)
                    if (id != null) return DocumentsContract.buildDocumentUriUsingTree(root.tree, id)
                    if (segs[0] == "..") break
                    depth--
                }
            }
        }
        return null
    }

    private fun walk(tree: Uri, chain: List<String>, segs: List<String>): String? {
        val stack = ArrayList(chain)
        for (seg in segs) {
            if (seg == "..") {
                if (stack.size <= 1) return null
                stack.removeAt(stack.size - 1)
            } else {
                stack.add(child(tree, stack[stack.size - 1], seg) ?: return null)
            }
        }
        return stack[stack.size - 1]
    }

    /** Document id of the entry called [name] in a folder. Folder listings are kept per document. */
    private fun child(tree: Uri, dirId: String, name: String): String? {
        val map = workChildren.getOrPut("$tree|$dirId") {
            val m = HashMap<String, String>()
            try {
                cr.query(
                    DocumentsContract.buildChildDocumentsUriUsingTree(tree, dirId),
                    arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                    null, null, null,
                )?.use { c ->
                    while (c.moveToNext()) {
                        val n = c.getString(1) ?: continue
                        m[n] = c.getString(0) ?: continue
                    }
                }
            } catch (_: Exception) {
            }
            m
        }
        map[name]?.let { return it }
        // Shared storage ignores case, and so do the systems most notes are written on.
        for (e in map.entries) if (e.key.equals(name, ignoreCase = true)) return e.value
        return null
    }

    // ---- web pictures (network threads) ----

    private fun loadRemote(g: Int, im: MdImage) {
        if (g != gen) return
        var size: IntArray? = null
        var file: File? = null
        try {
            val dir = File(app.cacheDir, "img")
            dir.mkdirs()
            val f = File(dir, cacheName(im.spec))
            if (!f.exists() || System.currentTimeMillis() - f.lastModified() > MAX_AGE_MS) {
                try {
                    download(im.spec, f)
                    trim(dir)
                } catch (e: Exception) {
                    // Offline: an outdated copy is better than none.
                    if (!f.exists()) throw e
                }
            }
            size = probe(f)
            file = f
        } catch (_: Exception) {
        } catch (_: OutOfMemoryError) {
        }
        if (size != null) post(g, im, MdImage.READY, file, size[0], size[1]) else post(g, im, MdImage.FAILED, null, 0, 0)
    }

    private fun download(url: String, to: File) {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 10_000
            c.readTimeout = 15_000
            c.setRequestProperty("Accept", "image/*")
            if (c.responseCode != HttpURLConnection.HTTP_OK) throw IOException("HTTP ${c.responseCode}")
            if (c.contentLengthLong > MAX_REMOTE_BYTES) throw IOException("too large")
            val tmp = File(to.path + ".tmp")
            var total = 0L
            c.inputStream.use { input ->
                FileOutputStream(tmp).use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > MAX_REMOTE_BYTES) throw IOException("too large")
                        output.write(buf, 0, n)
                    }
                }
            }
            if (!tmp.renameTo(to)) {
                tmp.delete()
                throw IOException("cache")
            }
        } finally {
            c.disconnect()
        }
    }

    /** Keeps the download cache small by dropping the pictures that were fetched longest ago. */
    private fun trim(dir: File) {
        val files = dir.listFiles() ?: return
        var total = files.sumOf { it.length() }
        if (total <= CACHE_MAX_BYTES) return
        for (f in files.sortedBy { it.lastModified() }) {
            if (total <= CACHE_MAX_BYTES / 2) break
            total -= f.length()
            f.delete()
        }
    }

    private fun cacheName(url: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
        val sb = StringBuilder(32)
        for (i in 0 until 16) sb.append(HEX[(d[i].toInt() shr 4) and 15]).append(HEX[d[i].toInt() and 15])
        return sb.toString()
    }

    // ---- decoding (worker threads) ----

    /** Width and height of the picture as it is displayed (rotation applied), or null if unreadable. */
    private fun probe(src: Any): IntArray? {
        if (Build.VERSION.SDK_INT >= 28) return Api28.probe(cr, src)
        val o = BitmapFactory.Options()
        o.inJustDecodeBounds = true
        legacyDecode(src, o)
        return if (o.outWidth > 0 && o.outHeight > 0) intArrayOf(o.outWidth, o.outHeight) else null
    }

    private fun decode(src: Any, w: Int, h: Int, wantWidth: Int): Bitmap? {
        // Never more pixels than are shown, and never a bitmap too large to be drawn.
        var scale = min(1.0, wantWidth.toDouble() / w)
        scale = min(scale, MAX_SIDE.toDouble() / max(w, h))
        scale = min(scale, sqrt(MAX_PIXELS.toDouble() / (w.toDouble() * h)))
        val tw = max(1, (w * scale).roundToInt())
        val th = max(1, (h * scale).roundToInt())
        if (Build.VERSION.SDK_INT >= 28) return Api28.decode(cr, src, tw, th)
        val o = BitmapFactory.Options()
        var sample = 1
        while (w / (sample * 2) >= tw && h / (sample * 2) >= th) sample *= 2
        o.inSampleSize = sample
        return legacyDecode(src, o)
    }

    private fun legacyDecode(src: Any, o: BitmapFactory.Options): Bitmap? {
        if (src is ByteArray) return BitmapFactory.decodeByteArray(src, 0, src.size, o)
        val input: InputStream = (if (src is File) FileInputStream(src) else cr.openInputStream(src as Uri)) ?: return null
        return input.use { BitmapFactory.decodeStream(it, null, o) }
    }

    /** Thrown out of the header callback: the size is all that was wanted. */
    private class Probed : RuntimeException() {
        override fun fillInStackTrace(): Throwable = this
    }

    @TargetApi(28)
    private object Api28 {
        private fun source(cr: ContentResolver, src: Any): ImageDecoder.Source = when (src) {
            is Uri -> ImageDecoder.createSource(cr, src)
            is File -> ImageDecoder.createSource(src)
            else -> ImageDecoder.createSource(ByteBuffer.wrap(src as ByteArray))
        }

        fun probe(cr: ContentResolver, src: Any): IntArray? {
            val out = IntArray(2)
            try {
                ImageDecoder.decodeBitmap(source(cr, src)) { _, info, _ ->
                    out[0] = info.size.width
                    out[1] = info.size.height
                    throw Probed()
                }
            } catch (_: Probed) {
            }
            return if (out[0] > 0 && out[1] > 0) out else null
        }

        fun decode(cr: ContentResolver, src: Any, tw: Int, th: Int): Bitmap =
            ImageDecoder.decodeBitmap(source(cr, src)) { d, _, _ ->
                // Software bitmaps can be drawn anywhere (also into a screenshot or a print).
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                d.setTargetSize(tw, th)
            }
    }

    companion object {
        private const val REMOTE_DELAY_MS = 600L
        private const val MAX_AGE_MS = 24L * 60 * 60 * 1000
        private const val MAX_REMOTE_BYTES = 16L shl 20
        private const val CACHE_MAX_BYTES = 48L shl 20
        private const val MAX_DATA_CHARS = 8 shl 20
        private const val MAX_SIDE = 4096
        private const val MAX_PIXELS = 4_000_000
        private const val HEX = "0123456789abcdef"

        fun isRemote(spec: String): Boolean =
            spec.startsWith("https://", ignoreCase = true) || spec.startsWith("http://", ignoreCase = true)

        /** "scheme:..." (but not a Windows drive letter). */
        fun hasScheme(spec: String): Boolean {
            val k = spec.indexOf(':')
            if (k < 2 || !spec[0].isLetter()) return false
            for (i in 1 until k) {
                val c = spec[i]
                if (!(c.isLetterOrDigit() || c == '+' || c == '.' || c == '-')) return false
            }
            return true
        }
    }
}
