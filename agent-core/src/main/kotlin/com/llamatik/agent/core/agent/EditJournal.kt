package com.llamatik.agent.core.agent

import com.llamatik.agent.core.host.AgentEnvironment

/**
 * Remembers what the files held before each accepted edit, grouped by turn (one task of the user), so the
 * last turn can be taken back. Only edits made through [EditApplyingToolExecutor] are known: whatever a
 * command did on its own (a formatter, a build) is not undone.
 */
class EditJournal {
    private class Entry(val path: String, val before: String?)

    private val turns = ArrayDeque<MutableList<Entry>>()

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
        if (turns.isEmpty()) turns.addLast(mutableListOf())
        val turn = turns.last()
        // Only the state before the turn matters: a second edit of the same file keeps the first original.
        if (turn.none { it.path == path }) turn += Entry(path, before)
    }

    @Synchronized
    fun canUndo(): Boolean = turns.any { it.isNotEmpty() }

    /** Paths changed in the turn [undoLastTurn] would take back. */
    @Synchronized
    fun pendingPaths(): List<String> = turns.lastOrNull { it.isNotEmpty() }?.map { it.path }.orEmpty()

    /** Puts every file edited in the latest turn back as it was (created files are deleted). Returns their paths. */
    @Synchronized
    fun undoLastTurn(env: AgentEnvironment): List<String> {
        while (turns.isNotEmpty() && turns.last().isEmpty()) turns.removeLast()
        val turn = turns.removeLastOrNull() ?: return emptyList()
        val restored = mutableListOf<String>()
        for (entry in turn.asReversed()) {
            if (entry.before == null) {
                // A host that cannot delete leaves the created file empty rather than keeping the agent's content.
                try { env.files.delete(entry.path) } catch (_: UnsupportedOperationException) { env.files.write(entry.path, "") }
            } else {
                env.files.write(entry.path, entry.before)
            }
            restored += entry.path
        }
        return restored.reversed()
    }

    private companion object { const val MAX_TURNS = 20 }
}
