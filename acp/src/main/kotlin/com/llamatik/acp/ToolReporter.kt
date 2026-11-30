package com.llamatik.acp

import com.agentclientprotocol.model.ToolKind
import com.llamatik.agent.core.tools.ToolCall

/** How the agent's tools are named and classified for the editor. */
internal object ToolLabels {
    fun title(call: ToolCall): String {
        val arg = call.arguments.values.firstOrNull().orEmpty().lineSequence().firstOrNull().orEmpty().take(60)
        return if (arg.isBlank()) call.name else "${call.name}: $arg"
    }

    fun kindOf(tool: String) = when {
        tool == "read_file" || tool == "list_files" || tool == "get_current_file" || tool == "get_selected_text" -> ToolKind.READ
        tool.startsWith("search") -> ToolKind.SEARCH
        tool == "write_file" || tool == "create_file" || tool == "replace_in_file" || tool == "apply_patch" -> ToolKind.EDIT
        tool.startsWith("terminal") -> ToolKind.EXECUTE
        tool.startsWith("git_") -> ToolKind.READ
        else -> ToolKind.OTHER
    }
}
