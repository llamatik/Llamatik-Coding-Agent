package com.llamatik.agent.core.agent

import com.llamatik.agent.core.host.AgentEnvironment

/**
 * [PromptSources] for hosts without an IDE: the project name is the directory name and the project
 * rules come from an instructions file at the project root (`LLAMATIK.md`, else `AGENTS.md`).
 */
class FilePromptSources(
    private val env: AgentEnvironment,
    private val hostName: String,
    private val aggressive: Boolean = false,
    /** How much of the instructions file is used; the rest is cut (and the model is told so). */
    private val maxInstructionChars: Int = DEFAULT_MAX_INSTRUCTION_CHARS,
) : PromptSources {
    override fun projectName(): String = env.files.rootPath.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')

    override fun pinnedInstructions(): String = ""

    override fun agentIdentity(): String =
        "You are Llamatik Code, an autonomous local development agent for the $hostName. " +
            "You plan, patch, review, and verify code locally — all source code stays on the user's machine."

    override fun chatIdentity(): String = "You are Llamatik Code, a local AI coding assistant for the $hostName."

    override fun skillsPromptAddition(): String = ""

    override fun rulesPromptBlock(): String {
        for (name in INSTRUCTION_FILES) {
            val text = runCatching { env.files.read(name) }.getOrNull()?.trim()
            if (!text.isNullOrBlank()) {
                val cut = if (text.length > maxInstructionChars) "\n[… $name cut at $maxInstructionChars characters]" else ""
                return "Project instructions ($name):\n${expandImports(text.take(maxInstructionChars))}$cut\n"
            }
        }
        return ""
    }

    /** A line that is only `@path/to/file.md` is replaced by that file (shortened), so the instructions file can stay small. */
    private fun expandImports(text: String): String {
        var imports = 0
        return text.lines().joinToString("\n") { line ->
            val path = IMPORT.matchEntire(line.trim())?.groupValues?.get(1)
            if (path == null || imports >= MAX_IMPORTS) return@joinToString line
            val body = runCatching { env.files.read(path).trim() }.getOrNull() ?: return@joinToString line
            imports++
            "[$path]\n" + body.take(MAX_IMPORT_CHARS) + if (body.length > MAX_IMPORT_CHARS) "\n[… cut]" else ""
        }
    }

    /** Notes the user saved with `#` in the terminal (`.llamatik/memory.md`); the newest are kept when it grows long. */
    override fun memoryPromptBlock(): String {
        val text = runCatching { env.files.read(MEMORY_FILE) }.getOrNull()?.trim()
        if (text.isNullOrBlank()) return ""
        return "Notes from the user ($MEMORY_FILE):\n${text.takeLast(MAX_MEMORY_CHARS)}\n"
    }
    override fun aggressiveMode(): Boolean = aggressive

    companion object {
        val INSTRUCTION_FILES = listOf("LLAMATIK.md", "AGENTS.md")
        const val DEFAULT_MAX_INSTRUCTION_CHARS = 2_000
        const val MAX_IMPORTS = 3
        const val MAX_IMPORT_CHARS = 1_500
        private val IMPORT = Regex("""@(\S+\.\w+)""")
        const val MEMORY_FILE = ".llamatik/memory.md"
        const val MAX_MEMORY_CHARS = 1_500
    }
}
