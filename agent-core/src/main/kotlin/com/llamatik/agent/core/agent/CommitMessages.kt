package com.llamatik.agent.core.agent

import com.llamatik.agent.core.backend.BackendConfig
import com.llamatik.agent.core.host.GitRunner

object CommitMessages {
    private const val CONTEXT_CHARS = 6_000

    /**
     * Has the model write a commit message for the working tree's changes (the staged ones, else all of them).
     * Blank when it wrote nothing usable. Blocks; throws [IllegalStateException] when the request fails or is cancelled.
     */
    fun draft(agent: CodingAgent, git: GitRunner, config: BackendConfig, control: RunControl = RunControl()): String {
        val status = git.status()
        val context = git.suggestCommitContext(CONTEXT_CHARS) +
            if (status.staged.isEmpty() && status.untracked.isNotEmpty()) "\nNew files: ${status.untracked.joinToString(", ")}" else ""
        return clean(agent.ask(AgentPrompts.COMMIT_SYSTEM, context, config, control))
    }

    /** Strips the code fences and quotes models like to wrap a message in. */
    fun clean(raw: String): String = raw.trim().removePrefix("```").removeSuffix("```").trim().trim('"', '\'', '`').trim()
}
