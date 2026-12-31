package io.github.cool0707.leafedit

import android.text.Editable
import android.text.Spannable
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.BackgroundColorSpan
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.TextView

/** Find & replace bar. Matches are shown as background spans so they stay visible while the query field has focus. */
class FindBar(
    val view: View,
    private val editor: EditorView,
    private val matchColor: Int,
    private val currentColor: Int,
    private val scrollTo: (Int) -> Unit,
    private val onClose: () -> Unit,
) {
    private class MatchSpan(color: Int) : BackgroundColorSpan(color)

    val query: EditText = view.findViewById(R.id.findQuery)
    private val replacement: EditText = view.findViewById(R.id.replaceText)
    private val count: TextView = view.findViewById(R.id.findCount)
    private val caseButton: TextView = view.findViewById(R.id.findCase)
    private val replaceRow: View = view.findViewById(R.id.replaceRow)
    private val expand: View = view.findViewById(R.id.findExpand)

    private var matches = IntArray(0)
    private var matchLen = 0
    private var current = -1
    private var caseSensitive = false
    private val refresh = Runnable { search(keepPosition = true) }

    val isOpen: Boolean get() = view.visibility == View.VISIBLE

    init {
        query.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = search(keepPosition = true)
        })
        query.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || (event != null && event.action == KeyEvent.ACTION_DOWN)) {
                step(if (event != null && event.isShiftPressed) -1 else 1)
                true
            } else event != null
        }
        view.findViewById<View>(R.id.findNext).setOnClickListener { step(1) }
        view.findViewById<View>(R.id.findPrev).setOnClickListener { step(-1) }
        view.findViewById<View>(R.id.findClose).setOnClickListener { onClose() }
        expand.setOnClickListener { setReplaceVisible(replaceRow.visibility != View.VISIBLE) }
        caseButton.setOnClickListener {
            caseSensitive = !caseSensitive
            caseButton.alpha = if (caseSensitive) 1f else 0.4f
            search(keepPosition = true)
        }
        caseButton.alpha = 0.4f
        view.findViewById<View>(R.id.replaceOne).setOnClickListener { replaceCurrent() }
        view.findViewById<View>(R.id.replaceAll).setOnClickListener { replaceAll() }
    }

    fun open(initial: String?) {
        view.visibility = View.VISIBLE
        if (!initial.isNullOrEmpty() && initial.indexOf('\n') < 0) query.setText(initial)
        query.requestFocus()
        query.selectAll()
        search(keepPosition = true)
    }

    fun close() {
        view.visibility = View.GONE
        editor.removeCallbacks(refresh)
        clearSpans()
        val t = editor.text
        if (current in matches.indices && matches[current] + matchLen <= t.length) {
            editor.setSelection(matches[current], matches[current] + matchLen)
        }
        matches = IntArray(0)
        current = -1
    }

    private fun setReplaceVisible(visible: Boolean) {
        replaceRow.visibility = if (visible && !editor.readOnly) View.VISIBLE else View.GONE
        expand.rotation = if (replaceRow.visibility == View.VISIBLE) 90f else 0f
    }

    /** Called when the document text or mode changed while the bar is open. */
    fun onDocumentChanged() {
        if (!isOpen) return
        if (editor.readOnly) setReplaceVisible(false)
        editor.removeCallbacks(refresh)
        editor.postDelayed(refresh, 120)
    }

    private fun clearSpans() {
        val t = editor.text
        for (sp in t.getSpans(0, t.length, MatchSpan::class.java)) t.removeSpan(sp)
    }

    private fun search(keepPosition: Boolean) {
        if (!isOpen) return
        val t = editor.text
        val q = query.text.toString()
        val anchor = when {
            keepPosition && current in matches.indices -> matches[current]
            else -> editor.selectionStart.coerceAtLeast(0)
        }
        clearSpans()
        matchLen = q.length
        if (q.isEmpty()) {
            matches = IntArray(0)
            current = -1
            count.text = ""
            return
        }
        val hay = t.toString()
        var found = IntArray(64)
        var n = 0
        var i = hay.indexOf(q, 0, !caseSensitive)
        while (i >= 0) {
            if (n == found.size) found = found.copyOf(n * 2)
            found[n++] = i
            i = hay.indexOf(q, i + q.length, !caseSensitive)
        }
        matches = found.copyOf(n)
        current = -1
        if (n > 0) {
            current = 0
            for (k in 0 until n) if (matches[k] >= anchor) { current = k; break }
        }
        paint()
    }

    private fun paint() {
        val t: Spannable = editor.text
        clearSpans()
        val n = matches.size
        if (n > 0 && current >= 0) {
            // Only a window of matches around the current one gets a span; thousands would slow editing down.
            val from = (current - MAX_SPANS / 2).coerceAtLeast(0)
            val to = (from + MAX_SPANS).coerceAtMost(n)
            for (k in from until to) {
                val a = matches[k]
                if (a + matchLen > t.length) break
                t.setSpan(MatchSpan(if (k == current) currentColor else matchColor), a, a + matchLen, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            scrollTo(matches[current])
        }
        count.text = if (n == 0) "0" else "${current + 1}/$n"
    }

    fun step(dir: Int) {
        if (matches.isEmpty()) return
        current = (current + dir + matches.size) % matches.size
        paint()
    }

    private fun replaceCurrent() {
        if (editor.readOnly || current !in matches.indices) return
        val a = matches[current]
        val t = editor.text
        if (a + matchLen > t.length) return
        val r = replacement.text.toString()
        t.replace(a, a + matchLen, r)
        editor.removeCallbacks(refresh)
        // Continue with the match after the replaced one.
        editor.setSelection((a + r.length).coerceAtMost(t.length))
        search(keepPosition = false)
    }

    private fun replaceAll() {
        if (editor.readOnly || matches.isEmpty()) return
        val t = editor.text
        val src = t.toString()
        val r = replacement.text.toString()
        val sb = StringBuilder(src.length)
        var last = 0
        for (a in matches) {
            if (a < last || a + matchLen > src.length) continue
            sb.append(src, last, a).append(r)
            last = a + matchLen
        }
        sb.append(src, last, src.length)
        // One replace = one undo step and one re-layout, however many matches there are.
        t.replace(0, t.length, sb.toString())
        editor.removeCallbacks(refresh)
        search(keepPosition = false)
    }

    private companion object {
        const val MAX_SPANS = 400
    }
}
