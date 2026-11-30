package com.llamatik.agent.core.host

import java.nio.file.Files
import java.nio.file.Path

/**
 * Commands the user chose to always allow in a project, kept in a text file (the CLI uses
 * `.llamatik/permissions.txt`), one `shell: <command>` per line. A command ending in `*` allows everything that
 * starts with it, except lines that chain further commands (`;`, `&&`, `|`, `` ` ``, `$(`, redirection).
 *
 * A host with its own settings storage can skip the file and reuse the matching through [matches].
 */
class PermissionRules(private val file: Path) {
    /** The commands (patterns) allowed, in file order. */
    fun commands(): List<String> {
        val lines = runCatching { Files.readAllLines(file) }.getOrDefault(emptyList())
        return lines.map { it.trim() }.filter { it.startsWith(PREFIX) }.map { it.removePrefix(PREFIX).trim() }.filter { it.isNotEmpty() }
    }

    fun allows(command: String): Boolean = commands().any { matches(it, command) }

    fun add(command: String) {
        val cmd = command.trim().lineSequence().first()
        if (cmd.isEmpty() || cmd in commands()) return
        file.parent?.let { Files.createDirectories(it) }
        Files.writeString(file, (runCatching { Files.readString(file) }.getOrDefault("").let { if (it.isEmpty() || it.endsWith("\n")) it else it + "\n" }) + PREFIX + " " + cmd + "\n")
    }

    /** Removes the rule at [index] (0-based); false when there is none. */
    fun remove(index: Int): Boolean {
        val all = commands()
        if (index !in all.indices) return false
        val kept = runCatching { Files.readAllLines(file) }.getOrDefault(emptyList()).toMutableList()
        val line = kept.indexOfFirst { it.trim() == "$PREFIX ${all[index]}" || it.trim() == "$PREFIX${all[index]}" }
        if (line < 0) return false
        kept.removeAt(line)
        Files.writeString(file, kept.joinToString("\n") + if (kept.isEmpty()) "" else "\n")
        return true
    }

    val path: Path get() = file

    companion object {
        private const val PREFIX = "shell:"
        private val CHAINING = listOf(";", "&&", "||", "|", "`", "$(", ">", "<", "\n")

        /** True when [rule] (a command, or a prefix ending in `*`) allows [command]. */
        fun matches(rule: String, command: String): Boolean {
            val cmd = command.trim()
            return if (rule.endsWith("*")) cmd.startsWith(rule.dropLast(1)) && CHAINING.none { it in cmd } else rule == cmd
        }
    }
}
