package com.llamatik.agent.core.agent

import com.llamatik.agent.core.tools.ToolCall
import com.llamatik.agent.core.tools.ToolExecutionContext
import com.llamatik.agent.core.tools.ToolResult
import java.nio.file.Files
import java.nio.file.Path

/**
 * A role for the agent: extra instructions and, optionally, the only tools it may use (a reviewer that cannot
 * edit, say). Defined as `<name>.md`; an optional header between `---` lines may hold `description:` and `tools:`.
 */
data class AgentProfile(val name: String, val description: String, val instructions: String, val tools: Set<String>?) {
    /** What goes into the system prompt while the profile is active. */
    fun prompt(): String = buildString {
        appendLine("# Role: $name")
        append(instructions.trim())
        if (tools != null) append("\nYou may only use these tools: ${tools.sorted().joinToString(", ")}.")
    }
}

class AgentProfiles(private val dirs: List<Path>) {
    /** Later directories win, so a project's profiles override the user's own. */
    fun all(): Map<String, AgentProfile> {
        val found = linkedMapOf<String, AgentProfile>()
        for (dir in dirs) {
            val files = runCatching { Files.list(dir).use { s -> s.filter { it.fileName.toString().endsWith(".md") }.toList() } }.getOrDefault(emptyList())
            for (file in files.sortedBy { it.fileName.toString() }) {
                val name = file.fileName.toString().removeSuffix(".md").lowercase()
                if (!NAME.matches(name)) continue
                val text = runCatching { Files.readString(file) }.getOrNull()?.trim().orEmpty()
                parse(name, text)?.let { found[name] = it }
            }
        }
        return found
    }

    companion object {
        private val NAME = Regex("[a-z0-9_-]+")

        fun parse(name: String, text: String): AgentProfile? {
            var body = text
            var description = ""
            var tools: Set<String>? = null
            if (text.startsWith("---")) {
                val end = text.indexOf("\n---", 3)
                if (end > 0) {
                    for (line in text.substring(3, end).lines()) {
                        val key = line.substringBefore(':').trim().lowercase()
                        val value = line.substringAfter(':', "").trim()
                        when (key) {
                            "description" -> description = value
                            "tools" -> tools = value.split(',', ' ').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                        }
                    }
                    body = text.substring(end + 4).trim()
                }
            }
            if (body.isBlank()) return null
            return AgentProfile(name, description.ifBlank { body.lineSequence().first { it.isNotBlank() }.trimStart('#', ' ').take(60) }, body, tools)
        }
    }
}

/** Refuses every tool outside [allowed] (null allows all), so a role cannot do what its profile rules out. */
class ToolRestrictingExecutor(
    private val delegate: ToolExecutor,
    private val allowed: () -> Set<String>?,
) : ToolExecutor by delegate {
    override fun execute(call: ToolCall, context: ToolExecutionContext): ToolResult {
        val only = allowed()
        if (only != null && call.name !in only) {
            return ToolResult(call.name, false, "Error: ${call.name} is not available in this role. You may only use: ${only.sorted().joinToString(", ")}.")
        }
        return delegate.execute(call, context)
    }
}
