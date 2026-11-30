package com.llamatik.agent.core.agent

import com.llamatik.agent.core.host.AgentEnvironment

/**
 * Commands run after the agent changed files (a compile, a linter, the tests). What they print is shown to the
 * model with the edit's result, so it sees its own mistakes at once. A failure is reduced to the compiler-style
 * diagnostics (`file:line: message`) when the output has them, else to the tail of the output.
 *
 * `$FILES` in a command stands for the changed paths, separated by spaces.
 */
class EditChecks(
    private val commands: List<String>,
    private val env: AgentEnvironment,
    private val timeoutMs: Long = 120_000,
) {
    /** [summary] is what the model is told; [ok] is false when any command failed or timed out. */
    data class Report(val ok: Boolean, val summary: String, val commands: List<String>)

    val enabled: Boolean get() = commands.isNotEmpty()

    fun run(paths: List<String>): Report {
        val files = paths.joinToString(" ")
        var ok = true
        val summary = StringBuilder()
        for (command in commands) {
            val full = command.replace("\$FILES", files)
            val result = env.shell.run(full, env.files.rootPath, timeoutMs)
            when {
                result.timedOut -> { ok = false; summary.appendLine("`$command` timed out.") }
                result.succeeded -> summary.appendLine("`$command` passed.")
                else -> {
                    ok = false
                    summary.appendLine("`$command` failed (exit ${result.exitCode}):")
                    summary.appendLine(digest(result.stdout + "\n" + result.stderr, env.files.rootPath))
                }
            }
        }
        if (!ok) summary.appendLine("Fix what these checks report before you finish.")
        return Report(ok, summary.toString().trim(), commands)
    }

    companion object {
        private const val MAX_DIAGNOSTICS = 10
        private const val TAIL_LINES = 30
        private const val MAX_CHARS = 3_000
        private val LOCATION = Regex("""(?:^|\s)(?:[ew]: )?(?:file://)?((?:[A-Za-z]:)?[\w./\\ -]*?[\w-]+\.\w{1,6}):(\d+)(?::\d+)?[:)]?\s*(.*)$""")
        private val SEVERE = Regex("""(\b(error|fatal|failed|exception)\b|^\s*e: )""", RegexOption.IGNORE_CASE)

        /** The `path:line: message` lines of compiler-style [output] (paths relative to [root]), or its last lines. */
        fun digest(output: String, root: String): String {
            val lines = output.lines().map { it.trimEnd() }.filter { it.isNotBlank() }
            val found = lines.mapNotNull { line ->
                if (!SEVERE.containsMatchIn(line)) return@mapNotNull null
                val m = LOCATION.find(line) ?: return@mapNotNull null
                val path = m.groupValues[1].removePrefix(root.trimEnd('/') + "/")
                "$path:${m.groupValues[2]}: ${m.groupValues[3].trim()}".trim()
            }.distinct()
            val text = if (found.isNotEmpty()) {
                found.take(MAX_DIAGNOSTICS).joinToString("\n") + if (found.size > MAX_DIAGNOSTICS) "\n… (${found.size} problems in all)" else ""
            } else lines.takeLast(TAIL_LINES).joinToString("\n")
            return text.take(MAX_CHARS)
        }
    }
}
