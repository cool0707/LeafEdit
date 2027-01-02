package io.github.cool0707.leafedit

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.text.format.DateUtils
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.KeyboardShortcutInfo
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import android.view.ViewStub
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.ImageButton
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import io.github.cool0707.leafedit.md.MdActions
import io.github.cool0707.leafedit.md.MdImage
import io.github.cool0707.leafedit.md.MdStyler
import java.io.File
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : Activity(), EditorView.Listener {

    /** The open document. Text itself lives in the editor. */
    private class Doc {
        var uri: Uri? = null
        var name = ""
        var markdown = false
        var charset: Charset = StandardCharsets.UTF_8
        var bom = false
        var eol = "\n"
        /** The user picked the encoding explicitly: keep using it when the file is re-read. */
        var forcedCharset = false
        var dirty = false
        /** Bumped on every edit. */
        var revision = 0
        /** Revision last written to the draft file. */
        var draftRevision = -1
    }

    /** Everything carried over an activity re-creation (theme, density, font scale, locale change). */
    private class Retained(
        val doc: Doc,
        val text: String,
        val undo: UndoHistory,
        val selStart: Int,
        val selEnd: Int,
        val anchor: Int,
        val reading: Boolean,
        val pendingAction: Int,
        val pendingUri: Uri?,
        val imeVisible: Boolean,
        val findOpen: Boolean,
        val findQuery: String?,
    )

    private lateinit var sp: SharedPreferences
    private lateinit var recents: Recents
    private lateinit var root: View
    private lateinit var main: View
    private lateinit var topBar: View
    private lateinit var title: TextView
    private lateinit var progress: View
    private lateinit var btnUndo: ImageButton
    private lateinit var btnRedo: ImageButton
    private lateinit var btnMode: ImageButton
    private lateinit var scroll: ScrollView
    private lateinit var editor: EditorView

    private var formatBar: View? = null
    private var findBar: FindBar? = null
    private var panel: View? = null
    private var panelBody: View? = null
    private var panelAdapter: RecentAdapter? = null

    private var doc = Doc()
    private var reading = false
    private var busy = 0
    private var loadSeq = 0
    private var pendingAction = ACTION_NONE
    private var pendingUri: Uri? = null

    private var insetL = 0
    private var insetT = 0
    private var insetR = 0
    private var insetB = 0
    private var imeVisible = false

    /** Offset of the first visible character; survives re-wrapping when the window width changes. */
    private var anchor = 0
    /** >= 0 while a scroll restore to that offset is waiting for the next layout. */
    private var pendingAnchor = -1
    /** With [pendingAnchor]: how far the top of the screen was below the top of that line. */
    private var pendingAnchorDy = 0

    private var ioExecutor: ExecutorService? = null
    private val ui = Handler(Looper.getMainLooper())
    private var backCallback: Any? = null

    // ---------------------------------------------------------------- lifecycle

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        val theme = newBase.getSharedPreferences(PREFS, MODE_PRIVATE).getInt(P_THEME, THEME_SYSTEM)
        if (theme != THEME_SYSTEM) {
            val c = Configuration()
            c.uiMode = if (theme == THEME_DARK) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
            applyOverrideConfiguration(c)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sp = getSharedPreferences(PREFS, MODE_PRIVATE)
        recents = Recents(sp)
        setContentView(R.layout.activity_main)
        root = findViewById(R.id.root)
        main = findViewById(R.id.main)
        topBar = findViewById(R.id.topBar)
        title = findViewById(R.id.title)
        progress = findViewById(R.id.progress)
        btnUndo = findViewById(R.id.btnUndo)
        btnRedo = findViewById(R.id.btnRedo)
        btnMode = findViewById(R.id.btnMode)
        scroll = findViewById(R.id.scroll)
        editor = findViewById(R.id.editor)

        editor.basePadding = dp(16)
        editor.maxContentWidth = dp(760)
        editor.styler.colors = MdStyler.Colors(
            marker = getColor(R.color.md_marker),
            secondary = getColor(R.color.text_secondary),
            link = getColor(R.color.md_link),
            tag = getColor(R.color.md_tag),
            codeBg = getColor(R.color.md_code_bg),
            highlight = getColor(R.color.md_highlight),
            quoteBar = getColor(R.color.md_quote_bar),
            rule = getColor(R.color.md_rule),
            onAccent = getColor(R.color.on_accent),
            accentStart = getColor(R.color.accent_start),
            accentEnd = getColor(R.color.accent_end),
            inkStart = getColor(R.color.accent_ink_start),
            inkEnd = getColor(R.color.accent_ink_end),
        )
        editor.listener = this
        findViewById<View>(R.id.topLine).background = accentBackground()
        editor.setAppearance(fontSize().toFloat(), sp.getBoolean(P_MONO, false), sp.getBoolean(P_WRAP, true))

        findViewById<View>(R.id.btnFiles).setOnClickListener { showPanel() }
        findViewById<View>(R.id.btnMore).setOnClickListener { showMenu(it) }
        btnUndo.setOnClickListener { editor.performUndo(); updateUndoButtons() }
        btnRedo.setOnClickListener { editor.performRedo(); updateUndoButtons() }
        btnMode.setOnClickListener { showModeMenu(it) }

        setupInsets()
        setupAnchorTracking()

        val retained = lastNonConfigurationInstance as? Retained
        if (retained != null) {
            restoreRetained(retained)
        } else if (savedInstanceState != null) {
            pendingAction = savedInstanceState.getInt(K_PENDING_ACTION, ACTION_NONE)
            pendingUri = savedInstanceState.getString(K_PENDING_URI)?.let(Uri::parse)
            restoreSession(null)
        } else {
            val viewUri = viewUri(intent)
            if (viewUri != null && !sp.getBoolean(S_DIRTY, false)) {
                applyMode()
                updateUi()
                tryPersist(intent)
                loadUri(viewUri)
            } else {
                // Bring back the unsaved draft first; the file from the intent is opened on top of it
                // through the usual "save changes?" question.
                restoreSession(if (viewUri != null) intent else null)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleViewIntent(intent)
    }

    private fun handleViewIntent(intent: Intent) {
        val u = viewUri(intent) ?: return
        if (u == doc.uri) return
        tryPersist(intent)
        hidePanel()
        runGuarded(ACTION_OPEN_URI, u)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(K_PENDING_ACTION, pendingAction)
        outState.putString(K_PENDING_URI, pendingUri?.toString())
    }

    override fun onRetainNonConfigurationInstance(): Any = Retained(
        doc, editor.text.toString(), editor.undo, editor.selectionStart, editor.selectionEnd, anchor, reading,
        pendingAction, pendingUri, imeVisible, findBar?.isOpen == true, findBar?.query?.text?.toString(),
    )

    override fun onPause() {
        super.onPause()
        if (sp.getBoolean(P_AUTOSAVE, false) && doc.dirty && doc.uri != null && busy == 0 && !isChangingConfigurations) {
            save(silent = true)
        }
    }

    override fun onStop() {
        super.onStop()
        // The process may be killed any time after this: make sure nothing typed can be lost.
        if (!isChangingConfigurations) saveSession()
    }

    override fun onDestroy() {
        super.onDestroy()
        editor.images.close()
        ioExecutor?.shutdown()
        ui.removeCallbacksAndMessages(null)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Rotation, fold/unfold, window resize: the views simply re-layout. The text re-wraps, so the
        // scroll position is restored from the anchor character once the new width is known.
        keepAnchor()
    }

    // ---------------------------------------------------------------- insets / back / keys

    private fun setupInsets() {
        root.setOnApplyWindowInsetsListener { _, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val i = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime(),
                )
                insetL = i.left; insetT = i.top; insetR = i.right; insetB = i.bottom
                imeVisible = insets.isVisible(WindowInsets.Type.ime())
            } else {
                @Suppress("DEPRECATION")
                run {
                    insetL = insets.systemWindowInsetLeft; insetT = insets.systemWindowInsetTop
                    insetR = insets.systemWindowInsetRight; insetB = insets.systemWindowInsetBottom
                }
            }
            applyInsets()
            insets
        }
    }

    private fun applyInsets() {
        topBar.setPadding(insetL, insetT, insetR, 0)
        main.setPadding(0, 0, 0, insetB)
        scroll.setPadding(insetL, 0, insetR, 0)
        formatBar?.setPadding(insetL, 0, insetR, 0)
        findBar?.view?.setPadding(insetL, 0, insetR, 0)
        panelBody?.setPadding(insetL, 0, 0, 0)
        panelBody?.findViewById<View>(R.id.panelContent)?.setPadding(0, insetT, 0, insetB)
    }

    private fun setupAnchorTracking() {
        scroll.setOnScrollChangeListener { _, _, _, _, _ ->
            // Between measure and layout the text is already re-wrapped while the scroll offset is
            // still the old one: offsets computed then would be garbage.
            if (pendingAnchor < 0 && editor.layout != null && !editor.isLayoutRequested) anchor = topAnchor()
        }
        editor.addOnLayoutChangeListener { _, l, _, r, _, ol, _, or, _ ->
            if (r - l != or - ol && or - ol > 0) keepAnchor()
        }
    }

    /** The text is about to re-wrap: keep the same character at the top of the screen afterwards. */
    private fun keepAnchor() {
        if (pendingAnchor < 0) restoreAnchorLater(anchor)
    }

    /** Scrolls so that the line containing [offset] is at the top, once the text has been laid out. */
    private fun restoreAnchorLater(offset: Int) {
        val scheduled = pendingAnchor >= 0
        pendingAnchor = offset.coerceAtLeast(0)
        if (!scheduled) scroll.post(anchorRunnable)
    }

    private val anchorRunnable: Runnable = object : Runnable {
        override fun run() {
            val a = pendingAnchor
            if (a < 0 || isDestroyed) return
            if (editor.layout == null || editor.isLayoutRequested || scroll.isLayoutRequested) {
                // Not laid out at the new size yet: try again right after the layout pass.
                val vto = scroll.viewTreeObserver
                vto.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
                    override fun onGlobalLayout() {
                        scroll.viewTreeObserver.removeOnGlobalLayoutListener(this)
                        scroll.post(this@MainActivity.anchorRunnable)
                    }
                })
                return
            }
            pendingAnchor = -1
            val dy = pendingAnchorDy
            pendingAnchorDy = 0
            restoreAnchor(a, dy)
        }
    }

    private fun topAnchor(): Int {
        val l = editor.layout ?: return 0
        val y = scroll.scrollY - editor.totalPaddingTop
        if (y <= 0) return 0
        return l.getLineStart(l.getLineForVertical(y))
    }

    private fun restoreAnchor(offset: Int, dy: Int) {
        val l = editor.layout
        if (l == null || (offset <= 0 && dy <= 0)) {
            scroll.scrollTo(0, 0)
        } else {
            val line = l.getLineForOffset(offset.coerceIn(0, editor.length()))
            val inLine = dy.coerceIn(0, (l.getLineBottom(line) - l.getLineTop(line) - 1).coerceAtLeast(0))
            scroll.scrollTo(0, l.getLineTop(line) + inLine + editor.totalPaddingTop)
        }
        anchor = topAnchor()
    }

    private fun scrollToOffset(offset: Int) {
        val l = editor.layout ?: return
        val line = l.getLineForOffset(offset.coerceIn(0, editor.length()))
        val top = l.getLineTop(line) + editor.totalPaddingTop
        val bottom = l.getLineBottom(line) + editor.totalPaddingTop
        val h = scroll.height
        if (top < scroll.scrollY + h / 8 || bottom > scroll.scrollY + h - h / 4) {
            scroll.scrollTo(0, (top - h / 3).coerceAtLeast(0))
        }
    }

    /** Closes the topmost overlay. Returns false when there is none (the system then leaves the app). */
    private fun handleBack(): Boolean {
        if (panelOpen()) {
            hidePanel()
            return true
        }
        if (findBar?.isOpen == true) {
            closeFind()
            return true
        }
        return false
    }

    // Still the only back hook before Android 13; newer versions go through updateBackCallback().
    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    @SuppressLint("GestureBackNavigation")
    override fun onBackPressed() {
        if (!handleBack()) super.onBackPressed()
    }

    /** Predictive back (Android 13+): only intercept back while an overlay is actually open. */
    private fun updateBackCallback() {
        if (Build.VERSION.SDK_INT < 33) return
        val needed = panelOpen() || findBar?.isOpen == true
        if (needed && backCallback == null) {
            backCallback = Api33.register(this) { handleBack() }
        } else if (!needed && backCallback != null) {
            Api33.unregister(this, backCallback!!)
            backCallback = null
        }
    }

    @TargetApi(33)
    private object Api33 {
        fun register(a: Activity, onBack: () -> Unit): Any {
            val cb = OnBackInvokedCallback { onBack() }
            a.onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb)
            return cb
        }

        fun unregister(a: Activity, cb: Any) {
            a.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb as OnBackInvokedCallback)
        }
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_ESCAPE && handleBack()) return true
        return super.onKeyUp(keyCode, event)
    }

    override fun onKeyShortcut(keyCode: Int, event: KeyEvent): Boolean {
        if (event.isCtrlPressed && !event.isAltPressed) {
            when (keyCode) {
                KeyEvent.KEYCODE_S -> { if (event.isShiftPressed) launchSaveAs() else save(); return true }
                KeyEvent.KEYCODE_O -> { launchPicker(); return true }
                KeyEvent.KEYCODE_N -> { runGuarded(if (event.isShiftPressed) ACTION_NEW_MD else ACTION_NEW_TEXT, null); return true }
                KeyEvent.KEYCODE_F, KeyEvent.KEYCODE_H -> { openFind(null); return true }
                KeyEvent.KEYCODE_E -> { if (doc.markdown) setReading(!reading); return true }
                KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_NUMPAD_ADD -> { onZoom(1); return true }
                KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> { onZoom(-1); return true }
                KeyEvent.KEYCODE_Z -> { if (event.isShiftPressed) editor.performRedo() else editor.performUndo(); updateUndoButtons(); return true }
                KeyEvent.KEYCODE_Y -> { editor.performRedo(); updateUndoButtons(); return true }
            }
        }
        return super.onKeyShortcut(keyCode, event)
    }

    override fun onProvideKeyboardShortcuts(data: MutableList<KeyboardShortcutGroup>, menu: Menu?, deviceId: Int) {
        val g = KeyboardShortcutGroup(getString(R.string.shortcuts))
        fun add(label: Int, key: Int, meta: Int = KeyEvent.META_CTRL_ON) =
            g.addItem(KeyboardShortcutInfo(getString(label), key, meta))
        add(R.string.save, KeyEvent.KEYCODE_S)
        add(R.string.save_as, KeyEvent.KEYCODE_S, KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON)
        add(R.string.open_file, KeyEvent.KEYCODE_O)
        add(R.string.new_file, KeyEvent.KEYCODE_N)
        add(R.string.find_replace, KeyEvent.KEYCODE_F)
        add(R.string.undo, KeyEvent.KEYCODE_Z)
        add(R.string.redo, KeyEvent.KEYCODE_Y)
        add(R.string.reading_view, KeyEvent.KEYCODE_E)
        add(R.string.fmt_bold, KeyEvent.KEYCODE_B)
        add(R.string.fmt_italic, KeyEvent.KEYCODE_I)
        add(R.string.fmt_link, KeyEvent.KEYCODE_K)
        data.add(g)
    }

    // ---------------------------------------------------------------- EditorView.Listener

    override fun onTextEdited() {
        doc.revision++
        if (!doc.dirty) {
            doc.dirty = true
            updateTitle()
        }
        updateUndoButtons()
        findBar?.onDocumentChanged()
    }

    override fun onOpenLink(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            toast(R.string.no_app_for_link)
        } catch (_: SecurityException) {
            toast(R.string.no_app_for_link)
        }
    }

    override fun onZoom(deltaSp: Int) = setFontSize(fontSize() + deltaSp)

    /** Lines are about to grow or shrink as pictures arrive: keep what is on screen where it is. */
    override fun onImagesReflow() {
        if (pendingAnchor >= 0) return
        val l = editor.layout ?: return
        val y = scroll.scrollY - editor.totalPaddingTop
        if (y <= 0) return
        val line = l.getLineForVertical(y)
        pendingAnchorDy = y - l.getLineTop(line)
        restoreAnchorLater(l.getLineStart(line))
    }

    override fun onImageAction(state: Int) {
        if (state == MdImage.NO_ACCESS) askImageFolder() else if (state == MdImage.REMOTE_OFF) askRemoteImages()
    }

    // ---------------------------------------------------------------- pictures

    /** The accent gradient of the window, as a background that shows the part its view covers. */
    private fun accentBackground() = AccentDrawable(getColor(R.color.accent_start), getColor(R.color.accent_end))

    private fun imageBase(): Uri? = doc.uri?.let { recents.imageBase(it.toString()) }?.let(Uri::parse)

    /** Tells the picture loader about the current document. Returns true when pictures must be looked up again. */
    private fun configureImages(): Boolean =
        editor.images.configure(doc.uri, imageBase(), sp.getBoolean(P_REMOTE_IMAGES, false))

    private fun reloadImages() {
        if (!doc.markdown) return
        keepAnchor()
        editor.restyleAll()
    }

    private fun askImageFolder() {
        AlertDialog.Builder(this)
            .setTitle(R.string.image_folder_title)
            .setMessage(R.string.image_folder_message)
            .setPositiveButton(R.string.choose_folder) { _, _ ->
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                val at = doc.uri
                // Start where the document is, when it comes from a provider that has folders.
                if (at != null && DocumentsContract.isDocumentUri(this, at)) i.putExtra(DocumentsContract.EXTRA_INITIAL_URI, at)
                try {
                    startActivityForResult(i, REQ_IMAGE_DIR)
                } catch (_: ActivityNotFoundException) {
                    toast(R.string.no_file_picker)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun askRemoteImages() {
        AlertDialog.Builder(this)
            .setTitle(R.string.remote_images)
            .setMessage(R.string.remote_images_message)
            .setPositiveButton(R.string.turn_on) { _, _ -> setRemoteImages(true) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun setRemoteImages(on: Boolean) {
        sp.edit().putBoolean(P_REMOTE_IMAGES, on).apply()
        if (configureImages()) reloadImages()
    }

    private fun onImageFolderPicked(tree: Uri) {
        try {
            contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {
            return
        }
        doc.uri?.let { recents.setImageBase(it.toString(), tree.toString()) }
        // What may be read changed even if the document's settings did not.
        editor.images.reset()
        configureImages()
        reloadImages()
    }

    // ---------------------------------------------------------------- UI state

    private fun updateUi() {
        updateTitle()
        updateUndoButtons()
    }

    private fun updateTitle() {
        val name = doc.name.ifEmpty { getString(R.string.untitled) }
        title.text = if (doc.dirty) "$name •" else name
    }

    private fun updateUndoButtons() {
        setEnabled(btnUndo, editor.undo.canUndo && !reading)
        setEnabled(btnRedo, editor.undo.canRedo && !reading)
    }

    private fun setEnabled(b: ImageButton, enabled: Boolean) {
        if (b.isEnabled == enabled) return
        b.isEnabled = enabled
        b.alpha = if (enabled) 1f else 0.35f
    }

    private fun setBusy(on: Boolean) {
        busy = (busy + if (on) 1 else -1).coerceAtLeast(0)
        progress.visibility = if (busy > 0) View.VISIBLE else View.GONE
    }

    private fun setReading(on: Boolean) {
        reading = on && doc.markdown
        applyMode()
    }

    /** Pushes the document type / view mode into the editor and the surrounding chrome. */
    private fun applyMode() {
        if (!doc.markdown) reading = false
        val mode = when {
            reading -> MdStyler.MODE_READING
            sp.getBoolean(P_SOURCE, false) -> MdStyler.MODE_SOURCE
            else -> MdStyler.MODE_LIVE
        }
        editor.setViewMode(mode)
        btnMode.visibility = if (doc.markdown) View.VISIBLE else View.GONE
        // The button shows the current view and opens the list of views.
        btnMode.setImageResource(
            when (mode) {
                MdStyler.MODE_READING -> R.drawable.ic_read
                MdStyler.MODE_SOURCE -> R.drawable.ic_code
                else -> R.drawable.ic_edit
            },
        )
        val label = getString(R.string.view_mode) + ": " + getString(
            when (mode) {
                MdStyler.MODE_READING -> R.string.reading_view
                MdStyler.MODE_SOURCE -> R.string.source_mode
                else -> R.string.mode_live
            },
        )
        btnMode.contentDescription = label
        btnMode.tooltipText = label
        val showFormat = doc.markdown && !reading
        if (showFormat && formatBar == null) inflateFormatBar()
        formatBar?.visibility = if (showFormat) View.VISIBLE else View.GONE
        if (reading) hideKeyboard()
        updateUndoButtons()
        findBar?.onDocumentChanged()
    }

    /** Live preview / source / reading, picked from the button in the top bar. */
    private fun showModeMenu(anchorView: View) {
        val pm = PopupMenu(this, anchorView)
        pm.inflate(R.menu.mode)
        val current = when {
            reading -> R.id.modeReading
            sp.getBoolean(P_SOURCE, false) -> R.id.modeSource
            else -> R.id.modeLive
        }
        pm.menu.findItem(current).isChecked = true
        pm.setOnMenuItemClickListener { item ->
            if (item.itemId != R.id.modeReading) {
                sp.edit().putBoolean(P_SOURCE, item.itemId == R.id.modeSource).apply()
            }
            setReading(item.itemId == R.id.modeReading)
            true
        }
        pm.show()
    }

    private fun inflateFormatBar() {
        val bar = findViewById<ViewStub>(R.id.formatStub).inflate()
        formatBar = bar
        fun on(id: Int, action: () -> Unit) = bar.findViewById<View>(id).setOnClickListener {
            if (!editor.readOnly) {
                if (!editor.hasEditFocus()) editor.requestFocus()
                action()
            }
        }
        fun table(id: Int, action: (EditorView) -> Unit) = on(id) { editor.tableCommand(action) }
        table(R.id.tblRowAbove) { MdActions.tableInsertRow(it, false) }
        table(R.id.tblRowBelow) { MdActions.tableInsertRow(it, true) }
        table(R.id.tblColLeft) { MdActions.tableInsertColumn(it, false) }
        table(R.id.tblColRight) { MdActions.tableInsertColumn(it, true) }
        table(R.id.tblRowDelete) { MdActions.tableDeleteRow(it) }
        table(R.id.tblColDelete) { MdActions.tableDeleteColumn(it) }
        table(R.id.tblAlignLeft) { MdActions.tableAlign(it, 1) }
        table(R.id.tblAlignCenter) { MdActions.tableAlign(it, 2) }
        table(R.id.tblAlignRight) { MdActions.tableAlign(it, 3) }
        on(R.id.fmtBold) { MdActions.toggleInline(editor, "**") }
        on(R.id.fmtItalic) { MdActions.toggleInline(editor, "*") }
        on(R.id.fmtStrike) { MdActions.toggleInline(editor, "~~") }
        on(R.id.fmtHighlight) { MdActions.toggleInline(editor, "==") }
        on(R.id.fmtCode) { MdActions.toggleInline(editor, "`") }
        on(R.id.fmtBullet) { MdActions.toggleBullet(editor) }
        on(R.id.fmtOrdered) { MdActions.toggleOrdered(editor) }
        on(R.id.fmtTask) { MdActions.toggleTask(editor) }
        on(R.id.fmtQuote) { MdActions.toggleQuote(editor) }
        on(R.id.fmtIndent) { MdActions.indent(editor, true) }
        on(R.id.fmtOutdent) { MdActions.indent(editor, false) }
        on(R.id.fmtCodeBlock) { MdActions.insertCodeBlock(editor) }
        on(R.id.fmtLink) { MdActions.insertLink(editor) }
        on(R.id.fmtTable) { MdActions.insertTable(editor) }
        bar.findViewById<View>(R.id.fmtHeading).setOnClickListener { anchorView ->
            val pm = PopupMenu(this, anchorView)
            pm.inflate(R.menu.heading)
            pm.setOnMenuItemClickListener { item ->
                val level = when (item.itemId) {
                    R.id.h1 -> 1; R.id.h2 -> 2; R.id.h3 -> 3; R.id.h4 -> 4; R.id.h5 -> 5; R.id.h6 -> 6
                    else -> 0
                }
                if (!editor.readOnly) MdActions.setHeading(editor, level)
                true
            }
            pm.show()
        }
        applyInsets()
        showTableButtons(editor.editingCell)
    }

    /**
     * While a table cell is edited, the format bar offers the table commands (rows, columns,
     * alignment) in place of the buttons that only make sense on a line of its own.
     */
    private fun showTableButtons(show: Boolean) {
        val bar = formatBar ?: return
        val group = bar.findViewById<View>(R.id.fmtTableGroup)
        if ((group.visibility == View.VISIBLE) == show) return
        group.visibility = if (show) View.VISIBLE else View.GONE
        for (id in BLOCK_BUTTONS) bar.findViewById<View>(id).visibility = if (show) View.GONE else View.VISIBLE
        bar.findViewById<View>(R.id.fmtScroll).scrollTo(0, 0)
    }

    override fun onTableCellEditing(active: Boolean) = showTableButtons(active)

    // ---------------------------------------------------------------- menu & settings

    private fun fontSize(): Int = sp.getInt(P_FONT_SIZE, 16)

    private fun setFontSize(size: Int) {
        val s = size.coerceIn(MIN_FONT, MAX_FONT)
        if (s == fontSize()) return
        sp.edit().putInt(P_FONT_SIZE, s).apply()
        applyAppearance()
    }

    private fun applyAppearance() {
        keepAnchor()
        editor.setAppearance(fontSize().toFloat(), sp.getBoolean(P_MONO, false), sp.getBoolean(P_WRAP, true))
        findBar?.onDocumentChanged()
    }

    private fun showMenu(anchorView: View) {
        val pm = PopupMenu(this, anchorView)
        pm.inflate(R.menu.main)
        val m = pm.menu
        m.findItem(R.id.menuMarkdown).isChecked = doc.markdown
        m.findItem(R.id.menuWrap).apply { isChecked = sp.getBoolean(P_WRAP, true) || doc.markdown; isEnabled = !doc.markdown }
        m.findItem(R.id.menuMono).apply { isChecked = sp.getBoolean(P_MONO, false) && !doc.markdown; isEnabled = !doc.markdown }
        m.findItem(R.id.menuAutosave).isChecked = sp.getBoolean(P_AUTOSAVE, false)
        m.findItem(R.id.menuImages).isVisible = doc.markdown
        m.findItem(R.id.menuRemoteImages).isChecked = sp.getBoolean(P_REMOTE_IMAGES, false)
        m.findItem(R.id.menuEncoding).title =
            "${getString(R.string.encoding)}  (${TextIO.encodingLabel(doc.charset, doc.bom)})"
        m.findItem(R.id.menuEol).title = "${getString(R.string.line_ending)}  (${eolLabel(doc.eol)})"
        pm.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.menuSave -> save()
                R.id.menuSaveAs -> launchSaveAs()
                R.id.menuFind -> openFind(null)
                R.id.menuMarkdown -> {
                    doc.markdown = !doc.markdown
                    editor.setMarkdown(doc.markdown)
                    applyMode()
                }
                R.id.menuWrap -> {
                    sp.edit().putBoolean(P_WRAP, !sp.getBoolean(P_WRAP, true)).apply()
                    applyAppearance()
                }
                R.id.menuMono -> {
                    sp.edit().putBoolean(P_MONO, !sp.getBoolean(P_MONO, false)).apply()
                    applyAppearance()
                }
                R.id.menuAutosave -> sp.edit().putBoolean(P_AUTOSAVE, !sp.getBoolean(P_AUTOSAVE, false)).apply()
                R.id.menuImageFolder -> askImageFolder()
                R.id.menuRemoteImages ->
                    if (sp.getBoolean(P_REMOTE_IMAGES, false)) setRemoteImages(false) else askRemoteImages()
                R.id.menuFontSize -> showFontSizeDialog()
                R.id.menuTheme -> showThemeDialog()
                R.id.menuEncoding -> showEncodingDialog()
                R.id.menuEol -> showEolDialog()
                else -> return@setOnMenuItemClickListener false
            }
            true
        }
        pm.show()
    }

    private fun eolLabel(eol: String) = when (eol) {
        "\r\n" -> "CRLF"
        "\r" -> "CR"
        else -> "LF"
    }

    private fun showFontSizeDialog() {
        val v = layoutInflater.inflate(R.layout.dialog_font_size, null)
        val label = v.findViewById<TextView>(R.id.fontSizeValue)
        val seek = v.findViewById<SeekBar>(R.id.fontSizeSeek)
        seek.max = MAX_FONT - MIN_FONT
        seek.progress = fontSize() - MIN_FONT
        label.text = getString(R.string.font_size_value, fontSize())
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                label.text = getString(R.string.font_size_value, p + MIN_FONT)
                label.textSize = (p + MIN_FONT).toFloat()
            }
            override fun onStartTrackingTouch(s: SeekBar) = Unit
            override fun onStopTrackingTouch(s: SeekBar) = setFontSize(s.progress + MIN_FONT)
        })
        label.textSize = fontSize().toFloat()
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.font_size).trimEnd('…'))
            .setView(v)
            .setPositiveButton(R.string.ok) { _, _ -> setFontSize(seek.progress + MIN_FONT) }
            .show()
    }

    private fun showThemeDialog() {
        val items = arrayOf(getString(R.string.theme_system), getString(R.string.theme_light), getString(R.string.theme_dark))
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.theme).trimEnd('…'))
            .setSingleChoiceItems(items, sp.getInt(P_THEME, THEME_SYSTEM)) { d, which ->
                d.dismiss()
                if (which != sp.getInt(P_THEME, THEME_SYSTEM)) {
                    sp.edit().putInt(P_THEME, which).apply()
                    recreate()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showEncodingDialog() {
        val encodings = TextIO.ENCODINGS.filter { TextIO.charsetOrNull(it.first) != null }
        val labels = encodings.map { TextIO.encodingLabel(TextIO.charsetOrNull(it.first)!!, it.second) }
        val currentLabel = TextIO.encodingLabel(doc.charset, doc.bom)
        var choice = labels.indexOf(currentLabel)
        val b = AlertDialog.Builder(this)
            .setTitle(getString(R.string.encoding).trimEnd('…'))
            .setSingleChoiceItems(labels.toTypedArray(), choice) { _, which -> choice = which }
            .setNegativeButton(R.string.cancel, null)
            .setNeutralButton(R.string.convert_on_save) { _, _ ->
                if (choice >= 0 && labels[choice] != currentLabel) {
                    doc.charset = TextIO.charsetOrNull(encodings[choice].first)!!
                    doc.bom = encodings[choice].second
                    doc.forcedCharset = true
                    markDirty()
                }
            }
        val uri = doc.uri
        if (uri != null) {
            b.setPositiveButton(R.string.reload_with_encoding) { _, _ ->
                if (choice < 0) return@setPositiveButton
                if (doc.dirty) toast(R.string.unsaved_reload_blocked)
                else loadUri(uri, forced = TextIO.charsetOrNull(encodings[choice].first))
            }
        }
        b.show()
    }

    private fun showEolDialog() {
        val values = arrayOf("\n", "\r\n", "\r")
        val items = arrayOf(getString(R.string.eol_lf), getString(R.string.eol_crlf), getString(R.string.eol_cr))
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.line_ending).trimEnd('…'))
            .setSingleChoiceItems(items, values.indexOf(doc.eol)) { d, which ->
                d.dismiss()
                if (values[which] != doc.eol) {
                    doc.eol = values[which]
                    markDirty()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun markDirty() {
        doc.revision++
        doc.dirty = true
        updateTitle()
    }

    // ---------------------------------------------------------------- find

    private fun openFind(initial: String?) {
        var fb = findBar
        if (fb == null) {
            val v = findViewById<ViewStub>(R.id.findStub).inflate()
            fb = FindBar(
                v, editor, getColor(R.color.find_match), getColor(R.color.find_current),
                scrollTo = { off ->
                    editor.revealLine(off)
                    scroll.post { scrollToOffset(off) }
                },
                onClose = { closeFind() },
            )
            findBar = fb
            applyInsets()
        }
        val a = editor.selectionStart
        val b = editor.selectionEnd
        val selected = if (a in 0 until b && b - a <= 200) editor.text.subSequence(a, b).toString() else null
        fb.open(initial ?: selected)
        updateBackCallback()
        showKeyboard(fb.query)
    }

    private fun closeFind() {
        findBar?.close()
        updateBackCallback()
        editor.requestFocus()
    }

    // ---------------------------------------------------------------- file panel

    private fun showPanel() {
        var p = panel
        if (p == null) {
            p = findViewById<ViewStub>(R.id.panelStub).inflate()
            panel = p
            panelBody = p.findViewById(R.id.panelBody)
            p.findViewById<View>(R.id.panelTitle).background = accentBackground()
            p.findViewById<View>(R.id.panelBand).background = accentBackground()
            p.findViewById<View>(R.id.panelScrim).setOnClickListener { hidePanel() }
            p.findViewById<View>(R.id.panelNewText).setOnClickListener { hidePanel(); runGuarded(ACTION_NEW_TEXT, null) }
            p.findViewById<View>(R.id.panelNewMd).setOnClickListener { hidePanel(); runGuarded(ACTION_NEW_MD, null) }
            p.findViewById<View>(R.id.panelOpen).setOnClickListener { hidePanel(); launchPicker() }
            val list = p.findViewById<ListView>(R.id.recentList)
            val adapter = RecentAdapter()
            panelAdapter = adapter
            list.adapter = adapter
            list.setOnItemClickListener { _, _, position, _ ->
                val item = adapter.items.getOrNull(position) ?: return@setOnItemClickListener
                hidePanel()
                val u = Uri.parse(item.uri)
                if (u != doc.uri) runGuarded(ACTION_OPEN_URI, u)
            }
            applyInsets()
        }
        hideKeyboard()
        panelHiding = false
        panelAdapter?.reload()
        p.findViewById<View>(R.id.recentEmpty).visibility =
            if (panelAdapter?.items.isNullOrEmpty()) View.VISIBLE else View.GONE
        val body = panelBody!!
        val scrim = p.findViewById<View>(R.id.panelScrim)
        p.visibility = View.VISIBLE
        body.animate().cancel()
        scrim.animate().cancel()
        body.translationX = -dp(304).toFloat()
        scrim.alpha = 0f
        body.animate().translationX(0f).setDuration(160).start()
        scrim.animate().alpha(1f).setDuration(160).start()
        updateBackCallback()
    }

    private fun hidePanel() {
        val p = panel ?: return
        if (p.visibility != View.VISIBLE || panelHiding) return
        panelHiding = true
        updateBackCallback()
        val body = panelBody!!
        val scrim = p.findViewById<View>(R.id.panelScrim)
        body.animate().cancel()
        scrim.animate().cancel()
        scrim.animate().alpha(0f).setDuration(120).start()
        body.animate().translationX(-body.width.toFloat()).setDuration(120).withEndAction {
            p.visibility = View.GONE
            panelHiding = false
        }.start()
    }

    private var panelHiding = false

    private fun panelOpen(): Boolean = panel?.visibility == View.VISIBLE && !panelHiding

    private inner class RecentAdapter : BaseAdapter() {
        var items: List<Recents.Item> = emptyList()

        fun reload() {
            items = recents.list()
            notifyDataSetChanged()
        }

        override fun getCount(): Int = items.size
        override fun getItem(position: Int): Any = items[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = convertView ?: layoutInflater.inflate(R.layout.recent_item, parent, false)
            val item = items[position]
            v.findViewById<TextView>(R.id.recentName).text = item.name.ifEmpty { item.uri }
            val whenText = DateUtils.getRelativeTimeSpanString(
                item.time, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE,
            )
            val where = describeLocation(Uri.parse(item.uri))
            v.findViewById<TextView>(R.id.recentDetail).text = if (where.isEmpty()) whenText else "$whenText · $where"
            val remove = v.findViewById<View>(R.id.recentRemove)
            // An ImageButton makes itself focusable whatever the layout says, and a list does not
            // take taps on a row that has something focusable in it.
            remove.isFocusable = false
            remove.setOnClickListener {
                forgetRecent(item.uri)
                reload()
                panel?.findViewById<View>(R.id.recentEmpty)?.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
            }
            return v
        }
    }

    private fun forgetRecent(uri: String) {
        recents.remove(uri)
        if (uri != doc.uri?.toString()) releasePermission(Uri.parse(uri))
    }

    private fun releasePermission(uri: Uri) {
        try {
            contentResolver.releasePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        } catch (_: Exception) {
            try {
                contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {
            }
        }
    }

    /** Folder part of a document URI, for display only. */
    private fun describeLocation(uri: Uri): String {
        val seg = uri.lastPathSegment ?: return ""
        val path = seg.substringAfter(':', seg)
        val dir = path.substringBeforeLast('/', "")
        return dir.trim('/')
    }

    // ---------------------------------------------------------------- opening

    private fun viewUri(i: Intent?): Uri? =
        if (i != null && (i.action == Intent.ACTION_VIEW || i.action == Intent.ACTION_EDIT)) i.data else null

    @SuppressLint("WrongConstant") // the flags are masked down to the two grant bits
    private fun tryPersist(i: Intent) {
        val u = i.data ?: return
        if (i.flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION == 0) return
        val modes = i.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        try {
            contentResolver.takePersistableUriPermission(u, modes)
        } catch (_: Exception) {
        }
    }

    /** Runs [action] right away, or after asking what to do with unsaved changes. */
    private fun runGuarded(action: Int, uri: Uri?) {
        if (!doc.dirty) {
            perform(action, uri)
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.save_changes_title)
            .setMessage(getString(R.string.save_changes_message, doc.name.ifEmpty { getString(R.string.untitled) }))
            .setPositiveButton(R.string.save) { _, _ ->
                pendingAction = action
                pendingUri = uri
                save()
            }
            .setNegativeButton(R.string.discard) { _, _ -> perform(action, uri) }
            .setNeutralButton(R.string.cancel, null)
            .show()
    }

    private fun perform(action: Int, uri: Uri?) {
        when (action) {
            ACTION_NEW_TEXT -> newDocument(false, focus = true)
            ACTION_NEW_MD -> newDocument(true, focus = true)
            ACTION_OPEN_URI -> if (uri != null) loadUri(uri)
        }
    }

    private fun newDocument(markdown: Boolean, focus: Boolean) {
        loadSeq++
        doc = Doc().also { it.markdown = markdown }
        reading = false
        configureImages()
        editor.setDocument("", markdown)
        applyMode()
        updateUi()
        restoreAnchorLater(0)
        draftFile().delete()
        if (focus) showKeyboard(editor.editTarget())
    }

    private fun launchPicker() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            // Not limited to text/*: many providers report .md and similar files as generic binary data.
            .setType("*/*")
        try {
            startActivityForResult(i, REQ_OPEN)
        } catch (_: ActivityNotFoundException) {
            toast(R.string.no_file_picker)
        }
    }

    private fun io(): ExecutorService =
        ioExecutor ?: Executors.newSingleThreadExecutor().also { ioExecutor = it }

    private fun loadUri(
        uri: Uri, forced: Charset? = null, selStart: Int = 0, selEnd: Int = 0, restoreAnchorAt: Int = 0,
        fromSession: Boolean = false,
    ) {
        val seq = ++loadSeq
        val cr = contentResolver
        setBusy(true)
        io().execute {
            var decoded: TextIO.Decoded? = null
            var error: Throwable? = null
            var name = ""
            var mime: String? = null
            try {
                val bytes = TextIO.read(cr, uri)
                decoded = TextIO.decode(bytes, forced)
                name = queryName(uri)
                mime = try { cr.getType(uri) } catch (_: Exception) { null }
            } catch (e: Exception) {
                error = e
            } catch (e: OutOfMemoryError) {
                error = TextIO.TooLargeException()
            }
            ui.post {
                if (isDestroyed) return@post
                setBusy(false)
                if (seq != loadSeq) return@post
                val d = decoded
                if (d == null) {
                    showOpenError(uri, error, fromSession)
                    return@post
                }
                doc = Doc().also {
                    it.uri = uri
                    it.name = name
                    it.markdown = isMarkdownName(name, mime)
                    it.charset = d.charset
                    it.bom = d.bom
                    it.eol = d.eol
                    it.forcedCharset = forced != null
                }
                reading = false
                configureImages()
                editor.setDocument(d.text, doc.markdown, selStart, selEnd)
                applyMode()
                updateUi()
                restoreAnchorLater(restoreAnchorAt)
                draftFile().delete()
                rememberRecent(uri, name)
                findBar?.onDocumentChanged()
            }
        }
    }

    private fun rememberRecent(uri: Uri, name: String) {
        for (dropped in recents.add(uri.toString(), name, System.currentTimeMillis())) {
            releasePermission(Uri.parse(dropped.uri))
        }
    }

    private fun showOpenError(uri: Uri, error: Throwable?, fromSession: Boolean) {
        val msg = when (error) {
            is SecurityException -> R.string.open_failed_access
            is TextIO.TooLargeException -> R.string.file_too_large
            is TextIO.NotTextException -> R.string.not_a_text_file
            else -> R.string.open_failed
        }
        if (error is SecurityException || error is java.io.FileNotFoundException) recents.remove(uri.toString())
        if (fromSession) {
            toast(msg)
        } else {
            AlertDialog.Builder(this).setMessage(msg).setPositiveButton(R.string.ok, null).show()
        }
    }

    private fun queryName(uri: Uri): String {
        if (uri.scheme == "content") {
            try {
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst() && !c.isNull(0)) return c.getString(0)
                }
            } catch (_: Exception) {
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: ""
    }

    private fun isMarkdownName(name: String, mime: String?): Boolean {
        if (mime == "text/markdown" || mime == "text/x-markdown") return true
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext == "md" || ext == "markdown" || ext == "mdown" || ext == "mkd" || ext == "mkdn" || ext == "mdx"
    }

    // ---------------------------------------------------------------- saving

    private fun launchSaveAs() {
        val suggested = doc.name.ifEmpty { getString(R.string.untitled) + if (doc.markdown) ".md" else ".txt" }
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(if (doc.markdown) "text/markdown" else "text/plain")
            .putExtra(Intent.EXTRA_TITLE, suggested)
        try {
            startActivityForResult(i, REQ_SAVE_AS)
        } catch (_: ActivityNotFoundException) {
            pendingAction = ACTION_NONE
            toast(R.string.no_file_picker)
        }
    }

    private fun save(silent: Boolean = false) {
        val uri = doc.uri
        if (uri == null) {
            if (!silent) launchSaveAs()
            return
        }
        val text = editor.text.toString()
        val cs = doc.charset
        val unicode = cs.name().startsWith("UTF", true)
        if (!unicode && !TextIO.canEncode(text, cs)) {
            if (silent) return
            AlertDialog.Builder(this)
                .setTitle(R.string.unencodable_title)
                .setMessage(getString(R.string.unencodable_message, TextIO.encodingLabel(cs, doc.bom)))
                .setPositiveButton(R.string.save_as_utf8) { _, _ ->
                    doc.charset = StandardCharsets.UTF_8
                    doc.bom = false
                    write(uri, text, false)
                }
                .setNeutralButton(R.string.save_anyway) { _, _ -> write(uri, text, false) }
                .setNegativeButton(R.string.cancel) { _, _ -> pendingAction = ACTION_NONE }
                .show()
            return
        }
        write(uri, text, silent)
    }

    private fun write(uri: Uri, text: String, silent: Boolean) {
        val d = doc
        val rev = d.revision
        val cs = d.charset
        val bom = d.bom
        val eol = d.eol
        val cr = contentResolver
        setBusy(true)
        io().execute {
            var error: Exception? = null
            var name: String? = null
            try {
                TextIO.write(cr, uri, TextIO.encode(text, cs, bom, eol))
                name = queryName(uri)
            } catch (e: Exception) {
                error = e
            }
            ui.post {
                if (isDestroyed) return@post
                setBusy(false)
                if (doc !== d) return@post
                if (error == null) {
                    if (!name.isNullOrEmpty()) {
                        d.name = name
                        if (!d.markdown && isMarkdownName(name, null)) {
                            d.markdown = true
                            editor.setMarkdown(true)
                            applyMode()
                        }
                    }
                    if (d.revision == rev) {
                        d.dirty = false
                        draftFile().delete()
                    }
                    updateUi()
                    rememberRecent(uri, d.name)
                    // Saved to a (new) place: pictures are looked up relative to it.
                    if (configureImages()) reloadImages()
                    if (!silent) toast(R.string.saved)
                    val action = pendingAction
                    val target = pendingUri
                    pendingAction = ACTION_NONE
                    pendingUri = null
                    if (!silent && action != ACTION_NONE) perform(action, target)
                } else {
                    pendingAction = ACTION_NONE
                    pendingUri = null
                    if (!silent) {
                        AlertDialog.Builder(this)
                            .setTitle(R.string.save_failed)
                            .setMessage(R.string.save_failed_detail)
                            .setPositiveButton(R.string.save_as) { _, _ -> launchSaveAs() }
                            .setNegativeButton(R.string.cancel, null)
                            .show()
                    }
                }
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        val uri = if (resultCode == RESULT_OK) data?.data else null
        when (requestCode) {
            REQ_OPEN -> if (uri != null) {
                persist(uri, data)
                if (uri != doc.uri) runGuarded(ACTION_OPEN_URI, uri)
            }
            REQ_IMAGE_DIR -> if (uri != null) onImageFolderPicked(uri)
            REQ_SAVE_AS -> if (uri != null) {
                persist(uri, data)
                doc.uri = uri
                save()
            } else {
                pendingAction = ACTION_NONE
                pendingUri = null
            }
        }
    }

    @SuppressLint("WrongConstant") // the flags are masked down to the two grant bits
    private fun persist(uri: Uri, data: Intent?) {
        val modes = (data?.flags ?: 0) and
            (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        try {
            contentResolver.takePersistableUriPermission(
                uri, if (modes != 0) modes else Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        } catch (_: Exception) {
        }
    }

    // ---------------------------------------------------------------- session (survives process death)

    private fun draftFile() = File(filesDir, "draft.txt")

    private fun saveSession() {
        val d = doc
        if (d.dirty) {
            if (d.draftRevision != d.revision) {
                try {
                    val tmp = File(filesDir, "draft.tmp")
                    tmp.writeText(editor.text.toString())
                    if (!tmp.renameTo(draftFile())) {
                        draftFile().delete()
                        tmp.renameTo(draftFile())
                    }
                    d.draftRevision = d.revision
                } catch (_: Exception) {
                }
            }
        } else {
            draftFile().delete()
        }
        sp.edit()
            .putString(S_URI, d.uri?.toString())
            .putString(S_NAME, d.name)
            .putBoolean(S_MD, d.markdown)
            .putString(S_CHARSET, d.charset.name())
            .putBoolean(S_BOM, d.bom)
            .putString(S_EOL, d.eol)
            .putBoolean(S_FORCED, d.forcedCharset)
            .putBoolean(S_DIRTY, d.dirty)
            .putInt(S_SEL_A, editor.selectionStart)
            .putInt(S_SEL_B, editor.selectionEnd)
            .putInt(S_ANCHOR, anchor)
            .apply()
    }

    private fun restoreSession(thenIntent: Intent?) {
        applyMode()
        updateUi()
        val uri = sp.getString(S_URI, null)?.let(Uri::parse)
        val dirty = sp.getBoolean(S_DIRTY, false)
        val selA = sp.getInt(S_SEL_A, 0).coerceAtLeast(0)
        val selB = sp.getInt(S_SEL_B, 0).coerceAtLeast(0)
        val anchorAt = sp.getInt(S_ANCHOR, 0)
        val charset = TextIO.charsetOrNull(sp.getString(S_CHARSET, "UTF-8") ?: "UTF-8") ?: StandardCharsets.UTF_8
        val forced = sp.getBoolean(S_FORCED, false)
        val draft = draftFile()
        if (dirty && draft.exists()) {
            val seq = ++loadSeq
            setBusy(true)
            io().execute {
                val text = try { draft.readText() } catch (_: Exception) { null }
                ui.post {
                    if (isDestroyed) return@post
                    setBusy(false)
                    if (seq != loadSeq) return@post
                    if (text != null) {
                        doc = Doc().also {
                            it.uri = uri
                            it.name = sp.getString(S_NAME, "") ?: ""
                            it.markdown = sp.getBoolean(S_MD, false)
                            it.charset = charset
                            it.bom = sp.getBoolean(S_BOM, false)
                            it.eol = sp.getString(S_EOL, "\n") ?: "\n"
                            it.forcedCharset = forced
                            it.dirty = true
                            it.revision = 1
                            it.draftRevision = 1
                        }
                        configureImages()
                        editor.setDocument(text, doc.markdown, selA, selB)
                        applyMode()
                        updateUi()
                        restoreAnchorLater(anchorAt)
                    }
                    if (thenIntent != null) handleViewIntent(thenIntent)
                }
            }
        } else if (uri != null) {
            loadUri(uri, if (forced) charset else null, selA, selB, anchorAt, fromSession = true)
        } else if (sp.getBoolean(S_MD, false)) {
            newDocument(true, focus = false)
        }
    }

    private fun restoreRetained(r: Retained) {
        doc = r.doc
        reading = r.reading
        pendingAction = r.pendingAction
        pendingUri = r.pendingUri
        configureImages()
        editor.setDocument(r.text, doc.markdown, r.selStart, r.selEnd, r.undo)
        applyMode()
        updateUi()
        restoreAnchorLater(r.anchor)
        if (r.findOpen) openFind(r.findQuery)
        else if (r.imeVisible && !reading) showKeyboard(editor.editTarget())
    }

    // ---------------------------------------------------------------- helpers

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun toast(res: Int) = Toast.makeText(this, res, Toast.LENGTH_SHORT).show()

    private fun showKeyboard(target: View) {
        target.requestFocus()
        target.post {
            getSystemService(InputMethodManager::class.java)?.showSoftInput(target, 0)
        }
    }

    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(root.windowToken, 0)
    }

    private companion object {
        /** Format bar buttons that work on whole lines: not offered inside a table cell. */
        val BLOCK_BUTTONS = intArrayOf(
            R.id.fmtHeading, R.id.fmtBullet, R.id.fmtOrdered, R.id.fmtTask, R.id.fmtQuote,
            R.id.fmtIndent, R.id.fmtOutdent, R.id.fmtCodeBlock, R.id.fmtTable,
        )

        const val PREFS = "leafedit"
        const val P_THEME = "theme"
        const val P_FONT_SIZE = "font_size"
        const val P_WRAP = "wrap"
        const val P_MONO = "mono"
        const val P_SOURCE = "source_mode"
        const val P_AUTOSAVE = "autosave"
        const val P_REMOTE_IMAGES = "remote_images"

        const val S_URI = "s_uri"
        const val S_NAME = "s_name"
        const val S_MD = "s_md"
        const val S_CHARSET = "s_charset"
        const val S_BOM = "s_bom"
        const val S_EOL = "s_eol"
        const val S_FORCED = "s_forced"
        const val S_DIRTY = "s_dirty"
        const val S_SEL_A = "s_sel_a"
        const val S_SEL_B = "s_sel_b"
        const val S_ANCHOR = "s_anchor"

        const val K_PENDING_ACTION = "pending_action"
        const val K_PENDING_URI = "pending_uri"

        const val THEME_SYSTEM = 0
        const val THEME_DARK = 2

        const val MIN_FONT = 10
        const val MAX_FONT = 40

        const val ACTION_NONE = 0
        const val ACTION_NEW_TEXT = 1
        const val ACTION_NEW_MD = 2
        const val ACTION_OPEN_URI = 3

        const val REQ_OPEN = 1
        const val REQ_SAVE_AS = 2
        const val REQ_IMAGE_DIR = 3
    }
}
