package com.llamatik.agent.core.commands

import java.nio.file.Files
import java.nio.file.Path

/**
 * Prompts the user saved as `<name>.md` files, run with `/<name> arguments`. `$ARGUMENTS` in the file stands for
 * what follows the name. Later directories win, so a project's commands override the user's own.
 * A host without a command line (an IDE) can offer the same prompts as menu entries or chat shortcuts.
 */
class CustomCommands(private val dirs: List<Path>) {
    data class Command(val name: String, val description: String, val body: String)

    fun all(): Map<String, Command> {
        val found = linkedMapOf<String, Command>()
        for (dir in dirs) {
            val files = runCatching { Files.list(dir).use { s -> s.filter { it.fileName.toString().endsWith(".md") }.toList() } }.getOrDefault(emptyList())
            for (file in files.sortedBy { it.fileName.toString() }) {
                val name = file.fileName.toString().removeSuffix(".md").lowercase()
                if (!NAME.matches(name)) continue
                val body = runCatching { Files.readString(file) }.getOrNull()?.trim().orEmpty()
                if (body.isEmpty()) continue
                val first = body.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trimStart('#', ' ').trim()
                found[name] = Command(name, if (first.length > 60) first.take(57) + "…" else first, body)
            }
        }
        return found
    }

    /** The prompt to send for [command] run with [arguments]. */
    fun prompt(command: Command, arguments: String): String = when {
        "\$ARGUMENTS" in command.body -> command.body.replace("\$ARGUMENTS", arguments)
        arguments.isNotBlank() -> command.body + "\n\n" + arguments
        else -> command.body
    }

    private companion object { val NAME = Regex("[a-z0-9_-]+") }
}
