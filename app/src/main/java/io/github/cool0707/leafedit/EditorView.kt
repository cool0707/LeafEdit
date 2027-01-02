package io.github.cool0707.leafedit

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.Typeface
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.Selection
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.TabStopSpan
import android.util.AttributeSet
import android.util.TypedValue
import android.view.ActionMode
import android.view.InputDevice
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import io.github.cool0707.leafedit.md.MdActions
import io.github.cool0707.leafedit.md.MdCheckbox
import io.github.cool0707.leafedit.md.MdImage
import io.github.cool0707.leafedit.md.MdImageLine
import io.github.cool0707.leafedit.md.MdLink
import io.github.cool0707.leafedit.md.MdOverlay
import io.github.cool0707.leafedit.md.MdReveal
import io.github.cool0707.leafedit.md.MdStyler
import io.github.cool0707.leafedit.md.MdTableRow
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The text area: an EditText with its own undo history, real tab stops, and (for Markdown
 * documents) live span-based styling.
 */
class EditorView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    EditText(context, attrs), MdStyler.Host, ImageLoader.Client {

    interface Listener {
        /** The text was changed by the user (or by an editing command). */
        fun onTextEdited()
        fun onOpenLink(url: String)
        /** Pinch / Ctrl+wheel zoom: change the font size by [deltaSp]. */
        fun onZoom(deltaSp: Int)
        /** Pictures finished loading: lines are about to change height (keep the scroll position). */
        fun onImagesReflow()
        /** A placeholder that needs the user was tapped; [state] is the picture's [MdImage.state]. */
        fun onImageAction(state: Int)
        /** A table cell started or stopped being edited in place. */
        fun onTableCellEditing(active: Boolean)
    }

    var listener: Listener? = null
    var undo = UndoHistory()
        private set
    val styler = MdStyler(this)
    val images = ImageLoader(context, this)
    private val cellEditor = CellEditor(this)

    /** A table cell is being edited in place, in a text field of its own over the cell. */
    val editingCell: Boolean get() = cellEditor.active

    /** The editor, or the cell that is edited in it, has the input focus. */
    fun hasEditFocus(): Boolean = hasFocus() || cellEditor.hasFocus()

    /** The view that text is typed into right now (for showing the keyboard). */
    fun editTarget(): View = cellEditor.target()

    /** Runs a command that changes the table around the cursor, then goes on editing in it. */
    fun tableCommand(action: (EditorView) -> Unit) {
        if (readOnly || !markdown) return
        cellEditor.close()
        action(this)
        removeCallbacks(revealRunnable)
        applyReveal()
    }

    var markdown = false
        private set
    var readOnly = false
        private set

    /** Text column is centered and limited to this width on wide windows (0 = no limit). */
    var maxContentWidth = 0
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
            }
        }
    var basePadding = 0

    private var prefMono = false
    private var prefWrap = true
    private var noWrap = false
    private var ready = false
    private var internal = 0
    private var bypassReadOnly = 0
    private var fullRestylePending = false
    private var contentWidth = 0

    private val revealRunnable = Runnable { applyReveal() }
    private val fullRestyleRunnable = Runnable {
        fullRestylePending = false
        restyleAll()
    }

    // Tap / pinch tracking
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var tapCandidate = false
    private var multiTouch = false
    private var scaleAccum = 1f
    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            scaleAccum *= d.scaleFactor
            if (scaleAccum > 1.12f) {
                scaleAccum = 1f
                listener?.onZoom(1)
            } else if (scaleAccum < 0.89f) {
                scaleAccum = 1f
                listener?.onZoom(-1)
            }
            return true
        }
    })

    init {
        // Double-tap-and-drag must stay a text selection gesture.
        scaleDetector.isQuickScaleEnabled = false
        scaleDetector.isStylusScaleEnabled = false
    }

    private val watcher = object : TextWatcher {
        private var removed = ""
        private var cStart = 0
        private var cCount = 0
        private var changed = false
        private var newlineAt = -1

        override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {
            if (internal > 0) return
            removed = if (count > 0) TextUtils.substring(s, start, start + count) else ""
        }

        override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {
            if (internal > 0) return
            cStart = start
            cCount = count
            val inserted = if (count > 0) TextUtils.substring(s, start, start + count) else ""
            changed = inserted != removed
            if (changed) undo.record(start, removed, inserted)
            newlineAt = if (markdown && changed && !undo.applying && before == 0 && count == 1 && inserted == "\n") start else -1
            removed = ""
        }

        override fun afterTextChanged(s: Editable) {
            if (internal > 0) return
            val start = cStart
            val count = cCount
            val nl = newlineAt
            val wasChanged = changed
            newlineAt = -1
            if (markdown) {
                val a = Selection.getSelectionStart(s)
                val b = Selection.getSelectionEnd(s)
                val ok = styler.restyle(s, start, start + count, if (a == b) a else -1)
                if (!ok) scheduleFullRestyle()
            }
            if (nl >= 0 && nl < s.length && s[nl] == '\n' && !MdActions.continueTable(this@EditorView, s, nl)) {
                MdActions.continueList(this@EditorView, s, nl)
            }
            if (markdown) {
                // The cell that is edited in place may hold something else now, or be gone.
                cellEditor.onDocumentChanged()
                removeCallbacks(revealRunnable)
                post(revealRunnable)
            }
            if (wasChanged) listener?.onTextEdited()
        }
    }

    init {
        isSaveEnabled = false
        setEditableFactory(object : Editable.Factory() {
            // Avoid copying the (already fully styled) text a second time on setText().
            override fun newEditable(source: CharSequence): Editable =
                source as? Editable ?: SpannableStringBuilder(source)
        })
        filters = arrayOf(InputFilter { _, _, _, dest, dstart, dend ->
            if (readOnly && bypassReadOnly == 0 && internal == 0) dest.subSequence(dstart, dend) else null
        })
        addTextChangedListener(watcher)
        customSelectionActionModeCallback = object : ActionMode.Callback {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean = true
            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
                if (readOnly) {
                    menu.removeItem(android.R.id.cut)
                    menu.removeItem(android.R.id.paste)
                    menu.removeItem(android.R.id.pasteAsPlainText)
                    menu.removeItem(android.R.id.replaceText)
                }
                return true
            }
            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean = false
            override fun onDestroyActionMode(mode: ActionMode) = Unit
        }
        ready = true
    }

    // ---- MdStyler.Host ----

    override fun measurePaint(): TextPaint = paint
    override fun tabWidthPx(): Float = paint.measureText("    ")
    override fun densityPx(dp: Float): Float = dp * resources.displayMetrics.density
    override fun textColor(): Int = currentTextColor
    override fun lineSpacingMultiplier(): Float = lineSpacingMultiplier
    override fun tableWidthPx(): Int = contentWidth
    override fun accentInkAt(y: Int): Int = accentAt(y, styler.colors.inkStart, styler.colors.inkEnd)
    override fun accentFillAt(y: Int): Int = accentAt(y, styler.colors.accentStart, styler.colors.accentEnd)
    override fun image(spec: String): MdImage = images.get(spec)
    override fun requestBitmap(image: MdImage, widthPx: Int) = images.requestBitmap(image, widthPx)
    override fun imageStatus(state: Int): String = context.getString(
        when (state) {
            MdImage.LOADING, MdImage.READY -> R.string.img_loading
            MdImage.NO_ACCESS -> R.string.img_no_access
            MdImage.NOT_FOUND -> R.string.img_not_found
            MdImage.REMOTE_OFF -> R.string.img_remote_off
            MdImage.UNSAVED -> R.string.img_unsaved
            else -> R.string.img_failed
        },
    )

    // ---- ImageLoader.Client ----

    override fun onImagesChanged(layout: Boolean) {
        if (!layout) {
            invalidate()
            return
        }
        val t = text
        var any = false
        for (sp in t.getSpans(0, t.length, MdImageLine::class.java)) {
            if (!sp.stale()) continue
            if (!any) {
                any = true
                listener?.onImagesReflow()
            }
            // Setting the span again makes the layout measure its line anew.
            t.setSpan(sp, t.getSpanStart(sp), t.getSpanEnd(sp), t.getSpanFlags(sp))
        }
        if (any) {
            requestLayout()
            invalidate()
        }
    }

    override fun isImageUsed(image: MdImage): Boolean {
        val t = text
        for (sp in t.getSpans(0, t.length, MdImageLine::class.java)) if (sp.contains(image)) return true
        return false
    }

    // ---- document / appearance ----

    /**
     * Replaces the whole document. The undo history is cleared unless [history] (the history of
     * this very text, kept across an activity re-creation) is passed in.
     */
    fun setDocument(text: String, markdown: Boolean, selStart: Int = 0, selEnd: Int = selStart, history: UndoHistory? = null) {
        this.markdown = markdown
        if (history != null) undo = history else undo.clear()
        // Spell checking a huge text is the single most expensive thing an EditText does.
        val base = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        val wanted = if (text.length > 200_000) base or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS else base
        if (inputType != wanted) setRawInputType(wanted)
        applyTypeface()
        install(text, selStart, selEnd)
    }

    fun setMarkdown(enabled: Boolean) {
        if (markdown == enabled) return
        markdown = enabled
        applyTypeface()
        restyleAll()
    }

    /** Applies font settings and rebuilds everything that depends on text metrics. */
    fun setAppearance(sizeSp: Float, monospace: Boolean, wrap: Boolean) {
        prefMono = monospace
        prefWrap = wrap
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        applyTypeface()
        restyleAll()
    }

    private fun applyTypeface() {
        typeface = if (prefMono && !markdown) Typeface.MONOSPACE else Typeface.DEFAULT
        val nw = !prefWrap && !markdown
        if (nw != noWrap) {
            noWrap = nw
            setHorizontallyScrolling(nw)
            requestLayout()
        }
    }

    fun setViewMode(mode: Int) {
        val old = styler.mode
        val ro = mode == MdStyler.MODE_READING
        if (readOnly != ro) {
            readOnly = ro
            isCursorVisible = !ro
            showSoftInputOnFocus = !ro
        }
        if (old == mode) return
        styler.mode = mode
        if (!markdown) return
        if (old == MdStyler.MODE_SOURCE || mode == MdStyler.MODE_SOURCE) {
            restyleAll()
        } else {
            val t = text
            if (mode == MdStyler.MODE_READING) styler.hideAll(t) else applyReveal()
        }
        cellEditor.sync()
    }

    /** Rebuilds all spans from scratch (one layout pass instead of one per span). */
    fun restyleAll() {
        removeCallbacks(fullRestyleRunnable)
        fullRestylePending = false
        val t = text
        install(t.toString(), selectionStart.coerceAtLeast(0), selectionEnd.coerceAtLeast(0))
    }

    private fun install(str: String, selStart: Int, selEnd: Int) {
        val sb = SpannableStringBuilder(str)
        val tab = tabWidthPx()
        if (tab > 0f) {
            for (k in 1..TAB_STOPS) {
                sb.setSpan(TabStopSpan.Standard((tab * k).roundToInt()), 0, sb.length, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
            }
        }
        val n = sb.length
        val a = selStart.coerceIn(0, n)
        val b = selEnd.coerceIn(0, n)
        cellEditor.drop()
        if (markdown) styler.styleAll(sb, if (a == b) a else -1)
        internal++
        try {
            setText(sb)
            setSelection(a, b)
        } finally {
            internal--
        }
        // The cursor may be in a table cell of the new text.
        removeCallbacks(revealRunnable)
        if (ready) post(revealRunnable)
    }

    private fun scheduleFullRestyle() {
        if (fullRestylePending) return
        fullRestylePending = true
        post(fullRestyleRunnable)
    }

    private fun applyReveal() {
        if (fullRestylePending) return
        if (!markdown) {
            cellEditor.close()
            return
        }
        val t = text
        val a = selectionStart
        val b = selectionEnd
        // While a range is selected the layout must not jump under the finger: keep things as they are.
        if (a >= 0 && a == b) styler.updateReveal(t, a)
        // A cursor on a rendered table row is edited in its cell.
        cellEditor.sync()
    }

    /**
     * Shows the Markdown source of the line at [pos] as if the cursor were on it. Search uses this:
     * a match inside hidden syntax or a rendered table row would otherwise be invisible.
     */
    fun revealLine(pos: Int) {
        if (!markdown || fullRestylePending) return
        val t = text
        if (pos in 0..t.length) {
            styler.updateReveal(t, pos, true)
            cellEditor.sync()
        }
    }

    override fun onSelectionChanged(selStart: Int, selEnd: Int) {
        super.onSelectionChanged(selStart, selEnd)
        if (!ready || internal > 0 || !markdown) return
        removeCallbacks(revealRunnable)
        post(revealRunnable)
    }

    /** Runs a programmatic edit that must go through even in reading mode. */
    fun edit(block: (Editable) -> Unit) {
        bypassReadOnly++
        try {
            block(text)
        } finally {
            bypassReadOnly--
        }
    }

    fun performUndo(): Boolean {
        if (readOnly) return false
        val pos = undo.undo(text)
        if (pos >= 0) setSelection(pos.coerceIn(0, text.length))
        return pos >= 0
    }

    fun performRedo(): Boolean {
        if (readOnly) return false
        val pos = undo.redo(text)
        if (pos >= 0) setSelection(pos.coerceIn(0, text.length))
        return pos >= 0
    }

    // ---- drawing ----

    private val visibleNow = Rect()
    private val drawnVisible = Rect()
    private var drawnWindowY = Int.MIN_VALUE
    private var windowY = 0
    private var windowHeight = 1
    private val location = IntArray(2)
    private val overlayPaint = TextPaint()

    /**
     * Accent colours depend on the position on screen, so a Markdown document is drawn again
     * whenever the part of it that is on screen changes (that is cheap: the text itself is kept
     * by the framework, and only what is visible is gone through).
     */
    private val preDraw = ViewTreeObserver.OnPreDrawListener {
        if (markdown && getLocalVisibleRect(visibleNow)) {
            getLocationInWindow(location)
            if (location[1] != drawnWindowY || visibleNow != drawnVisible) invalidate()
        }
        true
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewTreeObserver.addOnPreDrawListener(preDraw)
    }

    override fun onDetachedFromWindow() {
        viewTreeObserver.removeOnPreDrawListener(preDraw)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val l = layout
        if (!markdown || l == null || !getLocalVisibleRect(visibleNow)) {
            drawnVisible.setEmpty()
            drawnWindowY = Int.MIN_VALUE
            super.onDraw(canvas)
            return
        }
        getLocationInWindow(location)
        windowY = location[1]
        windowHeight = rootView.height.coerceAtLeast(1)
        drawnWindowY = windowY
        drawnVisible.set(visibleNow)
        // Only what is on screen, plus some margin: a long document is not walked through from
        // top to bottom on every frame, and pictures far away are not decoded.
        val margin = visibleNow.height() / 2
        val top = visibleNow.top - margin
        val bottom = visibleNow.bottom + margin
        canvas.save()
        canvas.clipRect(scrollX, top, scrollX + width, bottom)
        super.onDraw(canvas)
        val dy = totalPaddingTop
        val first = l.getLineForVertical((top - dy).coerceAtLeast(0))
        val last = l.getLineForVertical((bottom - dy).coerceAtLeast(0))
        val from = l.getLineStart(first)
        val to = l.getLineEnd(last)
        val t = text
        val spans = t.getSpans(from, to, MdOverlay::class.java)
        if (spans.isNotEmpty()) {
            canvas.translate(totalPaddingLeft.toFloat(), dy.toFloat())
            for (sp in spans) sp.drawOverlay(canvas, l, t, maxOf(from, t.getSpanStart(sp)), minOf(to, t.getSpanEnd(sp)), this, overlayPaint)
        }
        canvas.restore()
    }

    /** The colour between [start] and [end] for the height [y] of the text layout, by its position in the window. */
    private fun accentAt(y: Int, start: Int, end: Int): Int {
        return AccentDrawable.mix(start, end, (windowY + totalPaddingTop + y - scrollY).toFloat() / windowHeight)
    }

    // ---- layout ----

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val side = if (!noWrap && maxContentWidth > 0 && w > maxContentWidth + 2 * basePadding) (w - maxContentWidth) / 2 else basePadding
        if (side != paddingLeft || side != paddingRight) setPadding(side, paddingTop, side, paddingBottom)
        // Rendered tables size themselves to the text column; they are measured inside super.onMeasure().
        contentWidth = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) 0 else (w - 2 * side - 1).coerceAtLeast(0)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): android.view.inputmethod.InputConnection? {
        val ic = super.onCreateInputConnection(outAttrs)
        // Never switch to the full-screen "extract" editor: it would show the raw unstyled text.
        outAttrs.imeOptions = outAttrs.imeOptions or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        return ic
    }

    // ---- input ----

    override fun onTextContextMenuItem(id: Int): Boolean {
        when (id) {
            android.R.id.undo -> { performUndo(); return true }
            android.R.id.redo -> { performRedo(); return true }
            android.R.id.cut, android.R.id.pasteAsPlainText, android.R.id.replaceText -> if (readOnly) return true
            // Always paste as plain text: foreign formatting spans have no meaning in a text file.
            android.R.id.paste -> return if (readOnly) true else super.onTextContextMenuItem(android.R.id.pasteAsPlainText)
        }
        return super.onTextContextMenuItem(id)
    }

    override fun onKeyShortcut(keyCode: Int, event: KeyEvent): Boolean {
        if (event.isCtrlPressed && !event.isAltPressed) {
            when (keyCode) {
                KeyEvent.KEYCODE_Z -> {
                    if (event.isShiftPressed) performRedo() else performUndo()
                    return true
                }
                KeyEvent.KEYCODE_Y -> { performRedo(); return true }
                KeyEvent.KEYCODE_B -> if (markdown && !readOnly) { MdActions.toggleInline(this, "**"); return true }
                KeyEvent.KEYCODE_I -> if (markdown && !readOnly) { MdActions.toggleInline(this, "*"); return true }
                KeyEvent.KEYCODE_K -> if (markdown && !readOnly) { MdActions.insertLink(this); return true }
            }
        }
        return super.onKeyShortcut(keyCode, event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_TAB && !readOnly && !event.isCtrlPressed && !event.isAltPressed) {
            val a = selectionStart
            val b = selectionEnd
            if (markdown && a >= 0 && a == b && MdActions.tableTab(this, !event.isShiftPressed)) return true
            if (a >= 0 && (a != b || event.isShiftPressed || (markdown && MdActions.isListLine(text, a)))) {
                MdActions.indent(this, !event.isShiftPressed)
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_SCROLL && event.isFromSource(InputDevice.SOURCE_CLASS_POINTER) &&
            (event.metaState and KeyEvent.META_CTRL_ON) != 0
        ) {
            val v = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
            if (v != 0f) listener?.onZoom(if (v > 0) 1 else -1)
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    @SuppressLint("ClickableViewAccessibility") // clicks still go through super.onTouchEvent
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        scaleDetector.onTouchEvent(event)
        if (action == MotionEvent.ACTION_POINTER_DOWN && !multiTouch) {
            // Second finger: this is a pinch, not a text gesture.
            multiTouch = true
            tapCandidate = false
            scaleAccum = 1f
            parent?.requestDisallowInterceptTouchEvent(true)
            cancelSuper(event)
        }
        if (multiTouch) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) multiTouch = false
            return true
        }
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                tapCandidate = markdown && tapTargetAt(event.x, event.y) != null
            }
            MotionEvent.ACTION_MOVE ->
                if (tapCandidate && (abs(event.x - downX) > touchSlop || abs(event.y - downY) > touchSlop)) tapCandidate = false
            MotionEvent.ACTION_CANCEL -> tapCandidate = false
            MotionEvent.ACTION_UP -> {
                val quick = event.eventTime - event.downTime < ViewConfiguration.getLongPressTimeout()
                if (tapCandidate) {
                    tapCandidate = false
                    if (quick) {
                        val target = tapTargetAt(event.x, event.y)
                        if (target != null) {
                            // Swallow the tap so the cursor does not move (and the keyboard does not pop up).
                            cancelSuper(event)
                            performTap(target)
                            return true
                        }
                    }
                }
                if (quick && abs(event.x - downX) <= touchSlop && abs(event.y - downY) <= touchSlop) {
                    val state = imageActionAt(event.x, event.y)
                    if (state >= 0) {
                        val handled = super.onTouchEvent(event)
                        listener?.onImageAction(state)
                        return handled
                    }
                    // A rendered table row is one unit to the text layout: after the normal tap
                    // handling, move the cursor into the cell that was actually tapped.
                    val cell = tableCellOffsetAt(event.x, event.y)
                    if (cell >= 0) {
                        val handled = super.onTouchEvent(event)
                        if (selectionStart == selectionEnd) {
                            // The cell opens for editing, with its cursor where the finger was.
                            cellEditor.tapAt(event.x, event.y, tableColumnAt(event.x, event.y))
                            setSelection(cell.coerceAtMost(text.length))
                            removeCallbacks(revealRunnable)
                            post(revealRunnable)
                        }
                        return handled
                    }
                }
            }
        }
        return super.onTouchEvent(event)
    }

    /**
     * State of the picture placeholder under the given view coordinates when tapping it should do
     * something (ask for folder access, offer to load web pictures), else -1. While editing, the
     * first tap only moves the cursor to the line.
     */
    private fun imageActionAt(x: Float, y: Float): Int {
        if (!markdown || styler.mode == MdStyler.MODE_SOURCE) return -1
        val l = layout ?: return -1
        val lx = x - totalPaddingLeft + scrollX
        val ly = y - totalPaddingTop + scrollY
        if (ly < 0 || ly > l.height) return -1
        val line = l.getLineForVertical(ly.toInt())
        val t = text
        val pos = l.getLineStart(line)
        for (sp in t.getSpans(pos, pos, MdImageLine::class.java)) {
            val a = t.getSpanStart(sp)
            val b = t.getSpanEnd(sp)
            // Pictures sit on the last display line of their text line.
            if (a > pos || b <= pos || l.getLineEnd(line) < b) continue
            val im = sp.imageAt(lx, ly, l.getLineTop(line), l.getLineBottom(line)) ?: continue
            if (im.state != MdImage.NO_ACCESS && im.state != MdImage.REMOTE_OFF) continue
            if (!readOnly && t.getSpans(a, a, MdReveal::class.java).none { t.getSpanStart(it) == a }) continue
            return im.state
        }
        return -1
    }

    /** Offset of the end of the table cell under the given view coordinates, or -1 when there is none. */
    private fun tableCellOffsetAt(x: Float, y: Float): Int = tableHit(x, y, false)

    /** Column of the rendered table under the given view coordinates, or -1 when there is none. */
    private fun tableColumnAt(x: Float, y: Float): Int = tableHit(x, y, true)

    private fun tableHit(x: Float, y: Float, column: Boolean): Int {
        if (!markdown || readOnly || styler.mode != MdStyler.MODE_LIVE) return -1
        val l = layout ?: return -1
        val lx = x - totalPaddingLeft + scrollX
        val ly = y - totalPaddingTop + scrollY
        if (ly < 0 || ly > l.height) return -1
        val line = l.getLineForVertical(ly.toInt())
        val ls = l.getLineStart(line)
        val t = text
        for (row in t.getSpans(ls, ls, MdTableRow::class.java)) {
            if (t.getSpanStart(row) != ls) continue
            val rx = lx - l.getLineLeft(line)
            if (column) return if (row.row < 0) -1 else row.table.columnAt(rx)
            // A missing cell of a short row has no place in the text: the end of the line stands in for it.
            val off = row.offsetForX(rx)
            return if (row.row >= 0 && row.table.columnAt(rx) >= row.cellCount) l.getLineEnd(line).let { e ->
                if (e > ls && t[e - 1] == '\n') e - 1 else e
            } else ls + off
        }
        return -1
    }

    private fun cancelSuper(event: MotionEvent) {
        val c = MotionEvent.obtain(event)
        c.action = MotionEvent.ACTION_CANCEL
        super.onTouchEvent(c)
        c.recycle()
    }

    /** A checkbox or link under the given view coordinates, on a line whose syntax is collapsed. */
    private fun tapTargetAt(x: Float, y: Float): Any? {
        if (styler.mode == MdStyler.MODE_SOURCE) return null
        val l = layout ?: return null
        val t = text
        val lx = x - totalPaddingLeft + scrollX
        val ly = y - totalPaddingTop + scrollY
        if (ly < 0 || ly > l.height) return null
        val line = l.getLineForVertical(ly.toInt())
        if (lx < l.getLineLeft(line) - touchSlop || lx > l.getLineRight(line) + touchSlop) return null
        val off = l.getOffsetForHorizontal(line, lx)
        for (cb in t.getSpans(off, off, MdCheckbox::class.java)) {
            val a = t.getSpanStart(cb)
            val left = l.getPrimaryHorizontal(a)
            val right = left + MdCheckbox.widthFor(paint.textSize)
            if (lx >= left - touchSlop && lx <= right + touchSlop) return cb
        }
        for (link in t.getSpans(off, off, MdLink::class.java)) {
            val a = t.getSpanStart(link)
            val b = t.getSpanEnd(link)
            if (off < a || off > b || !isOpenable(link.url)) continue
            var revealed = false
            for (r in t.getSpans(off, off, MdReveal::class.java)) {
                if (t.getSpanStart(r) <= off && off <= t.getSpanEnd(r)) revealed = true
            }
            if (!revealed) return link
        }
        return null
    }

    private fun performTap(target: Any) {
        val t = text
        if (target is MdCheckbox) {
            val a = t.getSpanStart(target)
            if (a >= 0 && a + 3 <= t.length) edit { it.replace(a + 1, a + 2, if (target.checked) " " else "x") }
        } else if (target is MdLink) {
            listener?.onOpenLink(normalizeUrl(target.url))
        }
    }

    companion object {
        private const val TAB_STOPS = 32

        fun isOpenable(url: String): Boolean {
            val u = url.lowercase()
            return u.startsWith("http://") || u.startsWith("https://") || u.startsWith("mailto:") ||
                u.startsWith("tel:") || u.startsWith("www.")
        }

        fun normalizeUrl(url: String): String = if (url.lowercase().startsWith("www.")) "https://$url" else url
    }
}
