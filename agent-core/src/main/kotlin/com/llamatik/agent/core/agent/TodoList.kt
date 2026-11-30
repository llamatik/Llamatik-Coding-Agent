package com.llamatik.agent.core.agent

import com.llamatik.agent.core.tools.LlamatikTool
import com.llamatik.agent.core.tools.ToolCall
import com.llamatik.agent.core.tools.ToolExecutionContext
import com.llamatik.agent.core.tools.ToolResult

enum class TodoState { PENDING, IN_PROGRESS, DONE }

data class TodoItem(val text: String, val state: TodoState)

/** The checklist the model keeps for a multi-step task; it sends the whole list each time it changes. */
class TodoList {
    @Volatile var items: List<TodoItem> = emptyList()
        private set

    fun clear() { items = emptyList() }

    fun replace(text: String): List<TodoItem> {
        items = parse(text)
        return items
    }

    companion object {
        private val LINE = Regex("""^\s*(?:[-*]|\d+[.)])?\s*(?:\[(.?)])?\s*(.+?)\s*$""")

        fun parse(text: String): List<TodoItem> = text.lines().mapNotNull { line ->
            val m = LINE.find(line) ?: return@mapNotNull null
            val body = m.groupValues[2].takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val state = when (m.groupValues[1].trim().lowercase()) {
                "x", "✓", "✔" -> TodoState.DONE
                "~", ">", "-", "*" -> TodoState.IN_PROGRESS
                else -> TodoState.PENDING
            }
            TodoItem(body, state)
        }.take(MAX_ITEMS)

        fun render(items: List<TodoItem>): String = items.joinToString("\n") {
            val mark = when (it.state) { TodoState.DONE -> "[x]"; TodoState.IN_PROGRESS -> "[~]"; TodoState.PENDING -> "[ ]" }
            "$mark ${it.text}"
        }

        const val MAX_ITEMS = 20
    }
}

/** `todo_write`: replaces the checklist. It changes nothing in the project. */
class TodoWriteTool(private val list: TodoList) : LlamatikTool {
    override val name = "todo_write"
    override val description = "Keep a checklist for a task with several steps."

    override fun execute(call: ToolCall, context: ToolExecutionContext): ToolResult {
        val text = call.arguments["todos"] ?: return ToolResult(name, false, "Error: missing todos (one item per line).")
        val items = list.replace(text)
        if (items.isEmpty()) return ToolResult(name, false, "Error: the list has no items. Write one item per line, like: [ ] read the build file")
        return ToolResult(name, true, TodoList.render(items))
    }
}
