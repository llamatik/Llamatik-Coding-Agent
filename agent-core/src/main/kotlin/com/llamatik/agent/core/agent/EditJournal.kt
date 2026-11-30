package com.llamatik.agent.core.agent

import com.llamatik.agent.core.host.AgentEnvironment

/**
 * Remembers what the files held before each accepted edit, grouped by turn (one task of the user), so the
 * last turn can be taken back, and put back again with [redoLastUndo]. Only edits made through
 * [EditApplyingToolExecutor] are known: whatever a command did on its own (a formatter, a build) is not undone.
 */
class EditJournal {
    private class Entry(val path: String, val before: String?)

    /** A file as an undo found it (null content: it did not exist), to be written again by a redo. */
    private class Undone(val entry: Entry, val after: String?, val known: Boolean)

    private val turns = ArrayDeque<MutableList<Entry>>()
    private val undone = ArrayDeque<List<Undone>>()

    /** A new task starts: its edits are undone together. */
    @Synchronized
    fun beginTurn() {
        if (turns.lastOrNull()?.isEmpty() == true) return
        turns.addLast(mutableListOf())
        while (turns.size > MAX_TURNS) turns.removeFirst()
    }

    /** [before] is the file's content ahead of the edit, or null when the edit created it. */
    @Synchronized
    fun record(path: String, before: String?) {
        undone.clear() // a new edit makes the undone ones stale
        if (turns.isEmpty()) turns.addLast(mutableListOf())
        val turn = turns.last()
        // Only the state before the turn matters: a second edit of the same file keeps the first original.
        if (turn.none { it.path == path }) turn += Entry(path, before)
    }

    @Synchronized
    fun canUndo(): Boolean = turns.any { it.isNotEmpty() }

    @Synchronized
    fun canRedo(): Boolean = undone.isNotEmpty()

    /** Paths changed in the turn [undoLastTurn] would take back. */
    @Synchronized
    fun pendingPaths(): List<String> = turns.lastOrNull { it.isNotEmpty() }?.map { it.path }.orEmpty()

    /** Paths [redoLastUndo] would change again. */
    @Synchronized
    fun redoPaths(): List<String> = undone.lastOrNull()?.map { it.entry.path }.orEmpty()

    /** Puts every file edited in the latest turn back as it was (created files are deleted). Returns their paths. */
    @Synchronized
    fun undoLastTurn(env: AgentEnvironment): List<String> {
        while (turns.isNotEmpty() && turns.last().isEmpty()) turns.removeLast()
        val turn = turns.removeLastOrNull() ?: return emptyList()
        val redo = mutableListOf<Undone>()
        val restored = mutableListOf<String>()
        for (entry in turn.asReversed()) {
            val (after, known) = current(env, entry.path)
            redo += Undone(entry, after, known)
            if (entry.before == null) {
                // A host that cannot delete leaves the created file empty rather than keeping the agent's content.
                try { env.files.delete(entry.path) } catch (_: UnsupportedOperationException) { env.files.write(entry.path, "") }
            } else {
                env.files.write(entry.path, entry.before)
            }
            restored += entry.path
        }
        undone.addLast(redo.reversed())
        while (undone.size > MAX_TURNS) undone.removeFirst()
        return restored.reversed()
    }

    /** Applies the edits the last [undoLastTurn] took back. Files whose edited content could not be read are left alone. */
    @Synchronized
    fun redoLastUndo(env: AgentEnvironment): List<String> {
        val items = undone.removeLastOrNull() ?: return emptyList()
        val entries = mutableListOf<Entry>()
        val applied = mutableListOf<String>()
        for (item in items) {
            if (!item.known) continue
            if (item.after == null) {
                try { env.files.delete(item.entry.path) } catch (_: UnsupportedOperationException) { env.files.write(item.entry.path, "") }
            } else {
                env.files.write(item.entry.path, item.after)
            }
            entries += item.entry
            applied += item.entry.path
        }
        if (entries.isNotEmpty()) turns.addLast(entries)
        return applied
    }

    /** The file's content now: (content or null when absent, whether that could be told). */
    private fun current(env: AgentEnvironment, path: String): Pair<String?, Boolean> {
        val exists = try { env.files.exists(path) } catch (_: UnsupportedOperationException) { null }
        if (exists == false) return null to true
        val text = runCatching { env.files.read(path) }.getOrNull()
        return if (text != null) text to true else null to false
    }

    private companion object { const val MAX_TURNS = 20 }
}
