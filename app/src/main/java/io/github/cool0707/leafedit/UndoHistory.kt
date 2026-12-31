package io.github.cool0707.leafedit

import android.text.Editable

/**
 * Undo/redo history fed from a TextWatcher. Consecutive typing (including IME composing updates
 * and runs of backspaces) is merged into one step.
 */
class UndoHistory {
    private class Edit(@JvmField var start: Int, @JvmField var removed: String, @JvmField var inserted: String)
    private class Entry(@JvmField val edits: ArrayList<Edit>, @JvmField var time: Long, @JvmField var mergeable: Boolean)

    private val undoStack = ArrayList<Entry>()
    private val redoStack = ArrayList<Entry>()
    private var batch: Entry? = null
    private var batchDepth = 0
    private var mergeNext = false
    private var chars = 0L

    /** True while undo()/redo() is modifying the text. */
    var applying = false
        private set

    /** Injectable clock for tests. */
    var clock: () -> Long = { android.os.SystemClock.uptimeMillis() }

    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()

    fun clear() {
        undoStack.clear()
        redoStack.clear()
        batch = null
        batchDepth = 0
        mergeNext = false
        chars = 0
    }

    /** All edits recorded until the matching [endBatch] form a single undo step. */
    fun beginBatch() {
        if (batchDepth++ == 0) batch = Entry(ArrayList(), clock(), false)
    }

    fun endBatch() {
        if (batchDepth == 0) return
        if (--batchDepth == 0) {
            val b = batch
            batch = null
            if (b != null && b.edits.isNotEmpty()) push(b)
        }
    }

    /** The next recorded edit becomes part of the previous undo step (used for automatic follow-up edits). */
    fun mergeNextIntoPrevious() {
        mergeNext = undoStack.isNotEmpty()
    }

    fun record(start: Int, removed: String, inserted: String) {
        if (applying || (removed.isEmpty() && inserted.isEmpty())) return
        redoStack.clear()
        chars += removed.length + inserted.length
        val b = batch
        if (b != null) {
            b.edits.add(Edit(start, removed, inserted))
            return
        }
        val now = clock()
        val last = if (undoStack.isEmpty()) null else undoStack[undoStack.size - 1]
        if (last != null && mergeNext) {
            mergeNext = false
            last.edits.add(Edit(start, removed, inserted))
            last.mergeable = false
            return
        }
        mergeNext = false
        val breaks = inserted.indexOf('\n') >= 0
        if (last != null && last.mergeable && !breaks && now - last.time < MERGE_WINDOW_MS &&
            merge(last.edits[last.edits.size - 1], start, removed, inserted)
        ) {
            last.time = now
            return
        }
        val e = ArrayList<Edit>(1)
        e.add(Edit(start, removed, inserted))
        push(Entry(e, now, !breaks))
    }

    private fun push(entry: Entry) {
        undoStack.add(entry)
        while (undoStack.size > MAX_ENTRIES || (chars > MAX_CHARS && undoStack.size > 1)) {
            val old = undoStack.removeAt(0)
            for (e in old.edits) chars -= e.removed.length + e.inserted.length
        }
    }

    private fun merge(e: Edit, start: Int, removed: String, inserted: String): Boolean {
        val eEnd = e.start + e.inserted.length
        if (e.inserted.length > MAX_MERGED_LENGTH || e.removed.length > MAX_MERGED_LENGTH) return false
        // The new edit only touches text the previous edit inserted (typing on, IME re-composition).
        if (start >= e.start && start + removed.length <= eEnd) {
            val off = start - e.start
            e.inserted = e.inserted.substring(0, off) + inserted + e.inserted.substring(off + removed.length)
            return true
        }
        if (inserted.isEmpty() && e.inserted.isEmpty()) {
            if (start + removed.length == e.start) { // backspace run
                e.start = start
                e.removed = removed + e.removed
                return true
            }
            if (start == e.start) { // forward-delete run
                e.removed += removed
                return true
            }
        }
        return false
    }

    /** Reverts the last step. Returns the cursor position to restore, or -1 if nothing was done. */
    fun undo(text: Editable): Int {
        if (undoStack.isEmpty()) return -1
        val entry = undoStack.removeAt(undoStack.size - 1)
        var cursor = -1
        applying = true
        try {
            for (i in entry.edits.indices.reversed()) {
                val e = entry.edits[i]
                val end = e.start + e.inserted.length
                if (e.start < 0 || end > text.length) {
                    clear()
                    return -1
                }
                text.replace(e.start, end, e.removed)
                cursor = e.start + e.removed.length
            }
        } finally {
            applying = false
        }
        entry.mergeable = false
        redoStack.add(entry)
        return cursor
    }

    /** Re-applies the last undone step. Returns the cursor position to restore, or -1. */
    fun redo(text: Editable): Int {
        if (redoStack.isEmpty()) return -1
        val entry = redoStack.removeAt(redoStack.size - 1)
        var cursor = -1
        applying = true
        try {
            for (e in entry.edits) {
                val end = e.start + e.removed.length
                if (e.start < 0 || end > text.length) {
                    clear()
                    return -1
                }
                text.replace(e.start, end, e.inserted)
                cursor = e.start + e.inserted.length
            }
        } finally {
            applying = false
        }
        undoStack.add(entry)
        return cursor
    }

    private companion object {
        const val MERGE_WINDOW_MS = 1500L
        const val MAX_ENTRIES = 1000
        const val MAX_CHARS = 8_000_000L
        const val MAX_MERGED_LENGTH = 4000
    }
}
