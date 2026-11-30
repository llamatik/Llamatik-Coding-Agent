package com.llamatik.agent.core.session

import com.llamatik.agent.core.agent.AgentPrompts
import com.llamatik.agent.core.agent.CodingAgent
import com.llamatik.agent.core.agent.CodingLimits
import com.llamatik.agent.core.agent.ConfirmingToolExecutor
import com.llamatik.agent.core.agent.EditApplyingToolExecutor
import com.llamatik.agent.core.agent.EditChecks
import com.llamatik.agent.core.agent.PlanModeToolExecutor
import com.llamatik.agent.core.agent.PromptSources
import com.llamatik.agent.core.agent.ToolRestrictingExecutor
import com.llamatik.agent.core.backend.AssistantBackend
import com.llamatik.agent.core.host.AgentEnvironment
import com.llamatik.agent.core.host.PermissionPrompt
import com.llamatik.agent.core.model.EditProposal
import com.llamatik.agent.core.tools.builtin.CodingTools
import com.llamatik.agent.core.tools.builtin.ToolListExecutor

/** Builds the coding agent with everything a [WorkState] drives: todos, undo, plan mode, roles, checks. */
object WorkAgents {
    private val EDITING = setOf("replace_in_file", "write_file", "create_file", "terminal_run")

    fun create(
        backend: AssistantBackend,
        env: AgentEnvironment,
        state: WorkState,
        sources: PromptSources,
        limits: CodingLimits,
        permissions: PermissionPrompt,
        /** Shows a proposed edit and returns true to apply it. */
        review: (EditProposal) -> Boolean,
        checks: EditChecks? = null,
        planBackend: AssistantBackend? = null,
    ): CodingAgent {
        val tools = ToolRestrictingExecutor(
            PlanModeToolExecutor(
                EditApplyingToolExecutor(
                    delegate = ConfirmingToolExecutor(ToolListExecutor(CodingTools.tools(state.todos)), permissions),
                    env = env,
                    journal = state.journal,
                    review = review,
                ),
                active = { state.planMode },
            ),
            allowed = { state.profile?.tools },
        )
        return CodingAgent(
            backend = backend,
            env = env,
            tools = tools,
            toolSpecs = CodingTools.specs,
            sources = sources,
            limits = limits,
            extraInstructions = { listOfNotNull(if (state.planMode) AgentPrompts.PLAN_MODE else null, state.profile?.prompt()).joinToString("\n\n") },
            checks = checks,
            planBackend = planBackend,
            usePlanBackend = { state.planMode },
            canChange = { !state.planMode && (state.profile?.tools?.any { it in EDITING } ?: true) },
        )
    }
}
