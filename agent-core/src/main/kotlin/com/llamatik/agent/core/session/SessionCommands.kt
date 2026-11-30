package com.llamatik.agent.core.session

import com.llamatik.agent.core.agent.AgentPrompts
import com.llamatik.agent.core.agent.AgentProfiles
import com.llamatik.agent.core.agent.CodingAgent
import com.llamatik.agent.core.agent.CommitMessages
import com.llamatik.agent.core.agent.ContextUsage
import com.llamatik.agent.core.agent.RunControl
import com.llamatik.agent.core.backend.BackendConfig
import com.llamatik.agent.core.commands.CustomCommands
import com.llamatik.agent.core.host.AgentEnvironment
import com.llamatik.agent.core.host.PermissionKind
import com.llamatik.agent.core.host.PermissionRequest
import com.llamatik.agent.core.host.PermissionRules
import com.llamatik.agent.core.host.Processes
import com.llamatik.agent.core.model.ChatMessage
import com.llamatik.agent.core.model.ChatRole
import com.llamatik.agent.core.model.ChatSession
import java.nio.file.Path

/**
 * What a slash command produced. [text] is for the user (plain text, readable as markdown); a command that is
 * really a task (`/init`, your own commands) comes back as a [prompt] for the host to run as the next task.
 */
class CommandResult(
    val text: String = "",
    val prompt: String? = null,
    /** [text] says why the command failed. */
    val error: Boolean = false,
    /** False when the input is not a command this layer knows. */
    val handled: Boolean = true,
) {
    companion object { val NOT_HANDLED = CommandResult(handled = false) }
}

data class CommandInfo(val name: String, val description: String, val hint: String? = null)

/** What the front end provides to the commands. */
interface CommandHost {
    /** Asks the user; false means no. */
    fun confirm(request: PermissionRequest): Boolean

    /** A model request is under way (a spinner can show [label] until the result is closed). */
    fun busy(label: String): AutoCloseable = AutoCloseable {}
}

/**
 * The logic of the slash commands, independent of how they are shown: a terminal prints the text, an ACP editor
 * sends it as a message, an IDE can show it in its chat. The front end keeps its own `/help`, `/config` and exit.
 *
 * @param projectState the project's `.llamatik` directory (permission rules)
 */
class SessionCommands(
    private val agent: CodingAgent,
    private val env: AgentEnvironment,
    private val state: WorkState,
    private val host: CommandHost,
    private val config: () -> BackendConfig,
    private val storage: SessionStorage? = null,
    private val customCommands: CustomCommands? = null,
    private val profiles: AgentProfiles? = null,
    private val rules: PermissionRules? = null,
    /** True when a second model plans (`/plan` then says so). */
    private val hasPlanner: Boolean = false,
) {
    /** The commands, for menus and help. Your own commands (`.llamatik/commands`) are added. */
    fun catalog(): List<CommandInfo> = BUILT_IN + customCommands?.all()?.values?.map { CommandInfo(it.name, it.description, "arguments") }.orEmpty()

    /** Runs [input] (`/name arguments`). [control] lets the caller cancel commands that ask the model. */
    fun run(input: String, control: RunControl = RunControl()): CommandResult {
        val text = input.trim()
        if (!text.startsWith("/")) return CommandResult.NOT_HANDLED
        val name = text.drop(1).substringBefore(' ').lowercase()
        val args = text.substringAfter(' ', "").trim()
        return when (name) {
            "context" -> CommandResult(describe(agent.contextUsage(state.chat, config())))
            "clear" -> { state.chat = ChatSession(); state.todos.clear(); CommandResult("Conversation cleared.") }
            "compact" -> compact(args, control)
            "resume" -> resume(args)
            "undo" -> undo(tellModel = true)
            "redo" -> redo()
            "rewind" -> rewind(args)
            "plan" -> plan()
            "mode" -> mode(args)
            "yes" -> {
                state.setMode(if (state.mode == ApprovalMode.AUTO) ApprovalMode.ASK else ApprovalMode.AUTO)
                CommandResult("Auto-approve is ${if (state.mode == ApprovalMode.AUTO) "ON" else "off"}.")
            }
            "agent" -> agentRole(args)
            "stats" -> CommandResult(state.stats.render())
            "init" -> CommandResult(prompt = AgentPrompts.INIT)
            "diff" -> diff()
            "status" -> status()
            "commit" -> commit(control)
            "permissions" -> permissions(args)
            "memory" -> memory()
            else -> {
                val custom = customCommands?.all()?.get(name)
                if (custom != null) CommandResult(prompt = customCommands.prompt(custom, args)) else CommandResult.NOT_HANDLED
            }
        }
    }

    /** `#note`: saved to `.llamatik/memory.md` and used from the next message on. */
    fun remember(note: String): CommandResult {
        if (note.isBlank()) return CommandResult("Type # followed by a note to remember, e.g. #tests run with ./gradlew test")
        return try {
            val old = runCatching { env.files.read(MEMORY_FILE) }.getOrDefault("")
            env.files.write(MEMORY_FILE, (if (old.isEmpty() || old.endsWith("\n")) old else old + "\n") + "- ${note.trim()}\n")
            CommandResult("· Remembered in .llamatik/memory.md (used from the next message on)")
        } catch (e: Exception) {
            CommandResult("could not save the note: ${e.message}", error = true)
        }
    }

    /** Continues the latest saved conversation (`--continue`). */
    fun resumeLatest(): CommandResult {
        val latest = storage?.list()?.firstOrNull() ?: return CommandResult("No earlier conversation to continue in this project.")
        return load(latest.id)
    }

    // ── Conversation ─────────────────────────────────────────────────────────

    private fun compact(focus: String, control: RunControl): CommandResult {
        if (state.chat.messages.size < 2) return CommandResult("Nothing to compact yet.", error = true)
        val result = try {
            host.busy("Compacting").use { agent.compact(state.chat, config(), focus, control) }
        } catch (e: Exception) {
            return CommandResult(e.message ?: "Compacting failed", error = true)
        }
        state.turnStarts.clear()
        storage?.save(state.chat)
        return CommandResult("Compacted the conversation: about ${result.tokensBefore} → ${result.tokensAfter} tokens.")
    }

    private fun resume(args: String): CommandResult {
        val saved = storage?.list() ?: return CommandResult("Saved conversations are not available here.")
        if (saved.isEmpty()) return CommandResult("No saved conversations for this project yet.")
        val pick = args.toIntOrNull()
        if (pick == null) {
            val now = System.currentTimeMillis()
            val lines = saved.take(LISTED).mapIndexed { i, s -> "${(i + 1).toString().padStart(2)}. ${s.title}  (${s.messages} messages, ${ago(now - s.updated)})" }
            return CommandResult((lines + "Type /resume <number> to continue one.").joinToString("\n"))
        }
        val chosen = saved.take(LISTED).getOrNull(pick - 1) ?: return CommandResult("No conversation number $pick (try /resume).")
        return load(chosen.id)
    }

    /** Replaces the conversation with the saved one [id]. */
    fun load(id: String): CommandResult {
        val chat = storage?.load(id) ?: return CommandResult("That conversation could not be read.")
        state.chat = chat
        state.todos.clear()
        return CommandResult("Resumed \"${chat.title}\" (${chat.messages.size} messages).")
    }

    private fun undo(tellModel: Boolean): CommandResult {
        if (!state.journal.canUndo()) return CommandResult("No edits to undo.")
        val paths = state.journal.pendingPaths()
        if (!host.confirm(PermissionRequest(PermissionKind.OTHER, "Undo the changes to ${paths.joinToString(", ")}?"))) return CommandResult("Nothing undone.")
        val restored = try { state.journal.undoLastTurn(env) } catch (e: Exception) {
            return CommandResult("could not undo: ${e.message}", error = true)
        }
        if (tellModel && state.chat.messages.isNotEmpty()) {
            note("The user undid your last edits: ${restored.joinToString(", ")} are back to how they were before. Do not assume those changes exist.")
        }
        return CommandResult(restored.joinToString("") { "  ⎿ restored $it\n" } +
            "Undid the edits of the last task. (Changes made by commands are not undone; /redo puts them back.)")
    }

    private fun redo(): CommandResult {
        if (!state.journal.canRedo()) return CommandResult("Nothing to redo.")
        val paths = state.journal.redoPaths()
        if (!host.confirm(PermissionRequest(PermissionKind.OTHER, "Apply again the changes to ${paths.joinToString(", ")}?"))) return CommandResult("Nothing redone.")
        val applied = try { state.journal.redoLastUndo(env) } catch (e: Exception) {
            return CommandResult("could not redo: ${e.message}", error = true)
        }
        if (state.chat.messages.isNotEmpty()) note("The user put your edits back: ${applied.joinToString(", ")} have your changes again.")
        return CommandResult(applied.joinToString("\n") { "  ⎿ re-applied $it" })
    }

    private fun rewind(what: String): CommandResult {
        val scope = when (what.lowercase()) {
            "", "both" -> "both"
            "chat", "code" -> what.lowercase()
            else -> return CommandResult("Say what to rewind: /rewind chat, /rewind code or /rewind (both).")
        }
        val start = state.turnStarts.lastOrNull()
        if (start == null || start > state.chat.messages.size) return CommandResult("Nothing to rewind.")
        val out = StringBuilder()
        if (scope != "chat") out.appendLine(undo(tellModel = scope == "code").text)
        if (scope != "code") {
            val dropped = state.chat.messages.size - start
            while (state.chat.messages.size > start) state.chat.messages.removeAt(state.chat.messages.size - 1)
            state.turnStarts.removeAt(state.turnStarts.size - 1)
            storage?.save(state.chat)
            out.appendLine("Forgot the last task ($dropped messages).")
        }
        return CommandResult(out.toString().trimEnd())
    }

    /** Tells the model something happened outside its work, without asking it for anything. */
    private fun note(text: String) {
        state.chat.messages += ChatMessage(role = ChatRole.USER, content = text)
        state.chat.messages += ChatMessage(role = ChatRole.ASSISTANT, content = "Understood.")
        storage?.save(state.chat)
    }

    // ── Modes and roles ──────────────────────────────────────────────────────

    private fun plan(): CommandResult {
        state.setMode(if (state.planMode) state.modeBeforePlan else ApprovalMode.PLAN)
        return CommandResult(
            if (state.planMode) "Plan mode ON: the agent can read and search but cannot edit files or run commands" +
                (if (hasPlanner) ", and the planner model is in charge." else ".") + " Ask for a plan, then /plan again to let it work."
            else "Plan mode off.",
        )
    }

    private fun mode(args: String): CommandResult {
        val next = when (args.lowercase()) {
            "" -> ApprovalMode.entries[(state.mode.ordinal + 1) % ApprovalMode.entries.size]
            "ask", "default" -> ApprovalMode.ASK
            "edits", "accept-edits" -> ApprovalMode.EDITS
            "plan" -> ApprovalMode.PLAN
            "auto", "yes" -> ApprovalMode.AUTO
            else -> return CommandResult("Modes: ask, edits, plan, auto (no name cycles through them).")
        }
        state.setMode(next)
        return CommandResult(describe(next))
    }

    private fun agentRole(args: String): CommandResult {
        val all = profiles?.all().orEmpty()
        return when {
            args.isEmpty() -> {
                if (all.isEmpty()) CommandResult("No roles yet. Put one in .llamatik/agents/<name>.md (see the README).")
                else CommandResult(all.values.joinToString("\n") { "  ${it.name.padEnd(14)} ${it.description}" + if (it.name == state.profile?.name) "  (active)" else "" })
            }
            args == "off" || args == "none" -> { state.profile = null; CommandResult("Back to the default role.") }
            else -> {
                val chosen = all[args.lowercase()] ?: return CommandResult("No role named $args (try /agent).")
                state.profile = chosen
                CommandResult("Role: ${chosen.name}" + (chosen.tools?.let { " (tools: ${it.sorted().joinToString(", ")})" } ?: "") + ". /agent off to leave it.")
            }
        }
    }

    // ── Git ──────────────────────────────────────────────────────────────────

    private fun diff(): CommandResult {
        val git = env.git
        if (!git.isGitRepo()) return CommandResult("This project is not a git repository.")
        val unstaged = git.diff(staged = false, maxChars = DIFF_MAX_CHARS).trimEnd()
        val staged = git.diff(staged = true, maxChars = DIFF_MAX_CHARS).trimEnd()
        val untracked = git.status().untracked
        if (unstaged.isEmpty() && staged.isEmpty() && untracked.isEmpty()) return CommandResult("No changes.")
        return CommandResult(buildString {
            if (staged.isNotEmpty()) { appendLine("Staged changes"); appendLine(staged) }
            if (unstaged.isNotEmpty()) { appendLine("Unstaged changes"); appendLine(unstaged) }
            if (untracked.isNotEmpty()) appendLine("Untracked: ${untracked.joinToString(", ")}")
        }.trimEnd())
    }

    private fun status(): CommandResult {
        val st = env.git.status()
        if (!st.isGitRepo) return CommandResult("This project is not a git repository.")
        return CommandResult(buildString {
            appendLine("On branch ${st.branch}")
            fun section(title: String, files: List<String>) {
                if (files.isEmpty()) return
                appendLine("$title:"); files.forEach { appendLine("  $it") }
            }
            section("Staged", st.staged); section("Modified", st.unstaged); section("Untracked", st.untracked)
            if (st.staged.isEmpty() && st.unstaged.isEmpty() && st.untracked.isEmpty()) appendLine("Nothing to commit, working tree clean.")
        }.trimEnd())
    }

    private fun commit(control: RunControl): CommandResult {
        val git = env.git
        val st = git.status()
        if (!st.isGitRepo) return CommandResult("This project is not a git repository.")
        if (st.staged.isEmpty() && st.unstaged.isEmpty() && st.untracked.isEmpty()) return CommandResult("Nothing to commit.")
        val message = try {
            host.busy("Writing the commit message").use { CommitMessages.draft(agent, git, config(), control) }
        } catch (e: Exception) {
            return CommandResult(e.message ?: "Could not write the commit message", error = true)
        }
        if (message.isBlank()) return CommandResult("the model wrote no commit message", error = true)
        val stagedOnly = st.staged.isNotEmpty()
        val what = if (stagedOnly) "the ${st.staged.size} staged file(s)" else "all ${(st.unstaged + st.untracked).distinct().size} changed file(s)"
        val ok = host.confirm(PermissionRequest(PermissionKind.OTHER, "Commit $what with this message?", "Commit message:\n$message"))
        if (!ok) return CommandResult("Not committed.")
        val root = Path.of(env.files.rootPath)
        if (!stagedOnly) {
            val added = Processes.run(listOf("git", "add", "-A"), root)
            if (added.exitCode != 0) return CommandResult("git add failed: ${added.output.trim()}", error = true)
        }
        val done = Processes.run(listOf("git", "commit", "-F", "-"), root, input = message + "\n")
        return if (done.exitCode == 0) CommandResult(done.output.lineSequence().firstOrNull().orEmpty())
        else CommandResult("git commit failed: ${done.output.trim()}", error = true)
    }

    // ── Permissions and notes ────────────────────────────────────────────────

    private fun permissions(args: String): CommandResult {
        val saved = rules ?: return CommandResult("Saved rules are not available here.")
        val parts = args.split(Regex("\\s+"), limit = 2)
        return when (parts[0].lowercase()) {
            "remove", "rm" -> {
                val n = parts.getOrNull(1)?.trim()?.toIntOrNull()
                CommandResult(if (n != null && saved.remove(n - 1)) "Removed rule $n." else "Say which rule: /permissions remove <number>.")
            }
            "add" -> {
                val command = parts.getOrNull(1)?.trim().orEmpty()
                if (command.isEmpty()) CommandResult("Say what to allow: /permissions add ./gradlew test   (end with * to allow anything starting with it)")
                else { saved.add(command); CommandResult("Always allowed in this project: $command") }
            }
            else -> {
                val all = saved.commands()
                val head = "Mode: ${state.mode.name.lowercase()} (/mode changes it)"
                CommandResult(
                    if (all.isEmpty()) "$head\nNo saved rules. Answer p (always allow this command) when asked to run a command, or /permissions add <command>."
                    else "$head\nCommands always allowed in this project (${saved.path}):\n" + all.mapIndexed { i, c -> "${(i + 1).toString().padStart(2)}. $c" }.joinToString("\n"),
                )
            }
        }
    }

    private fun memory(): CommandResult {
        val text = runCatching { env.files.read(MEMORY_FILE) }.getOrNull()?.trim()
        return CommandResult(if (text.isNullOrEmpty()) "No notes yet. Type # followed by a note to remember something about this project." else "Notes ($MEMORY_FILE):\n$text")
    }

    private fun ago(millis: Long): String {
        val minutes = millis / 60_000
        return when {
            minutes < 1 -> "just now"
            minutes < 60 -> "$minutes min ago"
            minutes < 60 * 24 -> "${minutes / 60} h ago"
            else -> "${minutes / (60 * 24)} d ago"
        }
    }

    companion object {
        const val MEMORY_FILE = ".llamatik/memory.md"
        private const val LISTED = 10
        private const val DIFF_MAX_CHARS = 200_000

        fun describe(mode: ApprovalMode): String = when (mode) {
            ApprovalMode.ASK -> "Mode: ask. Every edit and command is confirmed."
            ApprovalMode.EDITS -> "Mode: edits. Edits are applied (you still see the diff); commands are still confirmed."
            ApprovalMode.PLAN -> "Mode: plan. The agent can look but not change anything."
            ApprovalMode.AUTO -> "Mode: auto. Edits and commands run without asking."
        }

        /** The context window as plain text, for front ends that cannot draw the terminal's grid. */
        fun describe(usage: ContextUsage): String {
            fun pct(tokens: Int) = if (usage.window > 0) "%.1f%%".format(java.util.Locale.ROOT, tokens * 100.0 / usage.window) else "-"
            val rows = listOf(
                "System prompt" to usage.system, "Tools" to usage.tools, "Project map" to usage.map, "Project rules" to usage.rules,
                "Memory" to usage.memory, "User messages" to usage.userMessages, "Assistant messages" to usage.assistantMessages,
                "Tool results" to usage.toolResults, "Free space" to usage.free, "Reserved for reply" to usage.reserved,
            ).filter { it.second > 0 }
            return buildString {
                appendLine("Context: about ${usage.used} of ${usage.window} tokens used (${pct(usage.used)}), ${usage.messageCount} messages.")
                rows.forEach { (label, tokens) -> appendLine("  $label: $tokens (${pct(tokens)})") }
                if (usage.trimmed > 0) appendLine("About ${usage.trimmed} tokens of the conversation are shortened or left out of requests to fit.")
                if (usage.free == 0) appendLine("The window is full: older turns are dropped on each request. /compact or /clear frees it.")
            }.trimEnd()
        }

        val BUILT_IN = listOf(
            CommandInfo("context", "How full the context window is"),
            CommandInfo("compact", "Summarize the conversation to free context", "what to keep (optional)"),
            CommandInfo("resume", "List earlier conversations, or continue number n", "number"),
            CommandInfo("undo", "Take back the edits of the last task"),
            CommandInfo("redo", "Put back the edits /undo took away"),
            CommandInfo("rewind", "Forget the last task: chat, code or both", "chat | code | both"),
            CommandInfo("plan", "Toggle plan mode: the agent may look but not change anything"),
            CommandInfo("mode", "Approval mode: ask, edits, plan, auto", "ask | edits | plan | auto"),
            CommandInfo("agent", "Act in a role from .llamatik/agents (off to leave it)", "role | off"),
            CommandInfo("stats", "Tokens per second and time spent this session"),
            CommandInfo("init", "Have the agent write LLAMATIK.md, the project notes it reads"),
            CommandInfo("diff", "Show uncommitted changes"),
            CommandInfo("status", "Show the git status"),
            CommandInfo("commit", "Write a commit message for the changes and commit them"),
            CommandInfo("permissions", "Commands always allowed in this project", "add <command> | remove <n>"),
            CommandInfo("memory", "Show the notes saved with #"),
            CommandInfo("clear", "Forget the conversation"),
            CommandInfo("yes", "Toggle auto-approve"),
        )
    }
}
