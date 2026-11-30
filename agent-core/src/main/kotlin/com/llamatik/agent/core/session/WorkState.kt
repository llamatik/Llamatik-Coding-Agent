package com.llamatik.agent.core.session

import com.llamatik.agent.core.agent.AgentProfile
import com.llamatik.agent.core.agent.EditJournal
import com.llamatik.agent.core.agent.TodoList
import com.llamatik.agent.core.model.ChatSession
import java.util.concurrent.CopyOnWriteArrayList

/** How much the agent may do without asking. */
enum class ApprovalMode(val label: String?) {
    /** Every edit and command is confirmed. */
    ASK(null),
    /** Edits are applied (the diff is still shown); commands are confirmed. */
    EDITS("edits"),
    /** The agent may look but not change anything. */
    PLAN("plan"),
    /** Edits and commands run without asking. */
    AUTO("auto"),
}

/**
 * Everything that belongs to one working session and is shared by its parts: the conversation, the checklist,
 * the edit journal for undo, the approval mode, the active role and the statistics. A front end (terminal, ACP,
 * IDE) holds one of these per session and lets [SessionCommands] and the agent work on it.
 */
class WorkState {
    /** Where each task of this conversation began in [chat], for `/rewind`. */
    val turnStarts = mutableListOf<Int>()

    @Volatile var chat: ChatSession = ChatSession()
        set(value) { field = value; turnStarts.clear() }

    val todos = TodoList()
    val journal = EditJournal()
    val stats = SessionStats()

    @Volatile var profile: AgentProfile? = null

    @Volatile var mode: ApprovalMode = ApprovalMode.ASK
        private set

    /** The mode to return to when plan mode ends. */
    @Volatile var modeBeforePlan: ApprovalMode = ApprovalMode.ASK
        private set

    private val listeners = CopyOnWriteArrayList<(ApprovalMode) -> Unit>()

    val planMode: Boolean get() = mode == ApprovalMode.PLAN

    /** Called after every change of mode, so a front end can keep its permission policy and its UI in step. */
    fun onModeChange(listener: (ApprovalMode) -> Unit) { listeners += listener }

    fun setMode(next: ApprovalMode) {
        if (next == ApprovalMode.PLAN && mode != ApprovalMode.PLAN) modeBeforePlan = mode
        if (next == mode) return
        mode = next
        listeners.forEach { it(next) }
    }

    /** Sets the mode and tells the listeners even when it did not change (the starting mode). */
    fun initMode(start: ApprovalMode) { mode = start; modeBeforePlan = start; listeners.forEach { it(start) } }

    /** A task is about to start: its edits and messages can be taken back together. */
    fun beginTask() {
        journal.beginTurn()
        turnStarts += chat.messages.size
    }
}
