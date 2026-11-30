package com.llamatik.agent.core.agent

import com.llamatik.agent.core.tools.ToolCall
import com.llamatik.agent.core.tools.ToolExecutionContext
import com.llamatik.agent.core.tools.ToolResult

/** While [active], tools that change something (edits, commands) are refused: the agent may only look and plan. */
class PlanModeToolExecutor(
    private val delegate: ToolExecutor,
    private val active: () -> Boolean,
    private val blocked: Set<String> = ToolPolicy.DEFAULT_EDIT_TOOLS + "terminal_run",
) : ToolExecutor by delegate {
    override fun execute(call: ToolCall, context: ToolExecutionContext): ToolResult {
        if (active() && call.name in blocked) {
            return ToolResult(call.name, false,
                "Error: plan mode is on, so nothing can be changed or run yet. Finish looking at the code, then give the user a short numbered plan and wait for their go-ahead.")
        }
        return delegate.execute(call, context)
    }
}
