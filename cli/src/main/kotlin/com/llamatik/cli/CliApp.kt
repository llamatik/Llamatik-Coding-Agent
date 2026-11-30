package com.llamatik.cli

import com.llamatik.agent.backends.BackendHandle
import com.llamatik.agent.core.agent.AgentPrompts
import com.llamatik.agent.core.agent.CodingAgent
import com.llamatik.agent.core.agent.CommitMessages
import com.llamatik.agent.core.agent.CodingListener
import com.llamatik.agent.core.agent.CodingOutcome
import com.llamatik.agent.core.agent.ConfirmingToolExecutor
import com.llamatik.agent.core.agent.EditApplyingToolExecutor
import com.llamatik.agent.core.agent.EditJournal
import com.llamatik.agent.core.agent.PlanModeToolExecutor
import com.llamatik.agent.core.agent.TodoList
import com.llamatik.agent.core.agent.TodoState
import com.llamatik.agent.core.agent.FilePromptSources
import com.llamatik.agent.core.agent.RunControl
import com.llamatik.agent.core.host.AgentEnvironment
import com.llamatik.agent.core.commands.CustomCommands
import com.llamatik.agent.core.host.Decision
import com.llamatik.agent.core.host.PermissionKind
import com.llamatik.agent.core.host.PermissionRequest
import com.llamatik.agent.core.host.PermissionRules
import com.llamatik.agent.core.model.ChatMessage
import com.llamatik.agent.core.model.ChatRole
import com.llamatik.agent.core.model.ChatSession
import com.llamatik.agent.core.model.EditProposal
import com.llamatik.agent.core.tools.ToolCall
import com.llamatik.agent.core.tools.ToolResult
import com.llamatik.agent.core.tools.builtin.CodingTools
import com.llamatik.agent.core.tools.builtin.ToolListExecutor
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

/**
 * The terminal session: reads tasks, runs the shared [AgentLoop] on the chosen backend, shows what the
 * agent does and asks before it changes anything.
 */
class CliApp(
    private val options: CliOptions,
    private val terminal: Terminal,
    /** Where conversations and your own commands live (`~/.llamatik`). */
    private val stateDir: Path = Path.of(System.getProperty("user.home"), ".llamatik"),
    private val backendFactory: () -> BackendHandle,
) {
    private val projectState: Path = options.workDir.resolve(".llamatik")
    private val permissions = TerminalPermissionPrompt(terminal, options.yes, PermissionRules(projectState.resolve("permissions.txt")))
    private val current = AtomicReference<RunControl?>(null)
    private val journal = EditJournal()
    private val todos = TodoList()
    private val store = SessionStore(stateDir, options.workDir)
    private val customCommands = CustomCommands(listOf(stateDir.resolve("commands"), projectState.resolve("commands")))
    @Volatile private var planMode = false

    /** Stops the task in progress (Ctrl-C). Returns false when nothing was running. */
    fun cancelCurrent(): Boolean {
        val control = current.get() ?: return false
        control.cancel()
        return true
    }

    fun run(): Int {
        if (options.help) { terminal.println(CliArgs.USAGE); return 0 }
        if (options.version) { terminal.println("llamatik $VERSION"); return 0 }

        val backend = try {
            backendFactory()
        } catch (e: Exception) {
            terminal.error(terminal.style(Style.RED, "error: ${e.message}"))
            return 2
        }
        backend.use { handle ->
            val env = AgentEnvironment.headless(options.workDir, permissions, userIgnoredDirs = { options.ignoredDirs })
            val executor = PlanModeToolExecutor(
                EditApplyingToolExecutor(
                    delegate = ConfirmingToolExecutor(ToolListExecutor(CodingTools.tools(todos)), permissions),
                    env = env,
                    journal = journal,
                    review = ::reviewEdit,
                ),
                active = { planMode },
            )
            val agent = CodingAgent(
                backend = if (options.debug) DebugBackend(handle.backend, terminal) else handle.backend,
                env = env,
                tools = executor,
                toolSpecs = CodingTools.specs,
                sources = FilePromptSources(env, "terminal", options.aggressive),
                limits = options.limits,
                extraInstructions = { if (planMode) AgentPrompts.PLAN_MODE else "" },
            )
            val session = Session(agent, handle, env)
            return if (options.prompt != null) {
                if (session.runTask(options.prompt) == Outcome.OK) 0 else 1
            } else {
                interactive(session, handle)
            }
        }
    }

    private enum class Outcome { OK, FAILED, CANCELLED }

    private inner class Session(val agent: CodingAgent, val handle: BackendHandle, val env: AgentEnvironment) {
        var chat = ChatSession()

        fun runTask(prompt: String): Outcome {
            journal.beginTurn()
            val control = RunControl()
            val view = TerminalView()
            current.set(control)
            val outcome = try {
                agent.run(chat, prompt, handle.config, view, control)
            } catch (e: Exception) {
                // One broken task must not end the session (and the conversation with it).
                CodingOutcome.Failed("${e.javaClass.simpleName}: ${e.message ?: "unexpected failure"}")
            } finally {
                current.set(null)
                view.finish()
                if (options.prompt == null) store.save(chat)
            }
            return when (outcome) {
                CodingOutcome.Done -> Outcome.OK
                CodingOutcome.Cancelled -> {
                    terminal.println(terminal.style(Style.YELLOW, "Cancelled."))
                    Outcome.CANCELLED
                }
                is CodingOutcome.Failed -> {
                    terminal.error(terminal.style(Style.RED, "error: ${outcome.message}"))
                    Outcome.FAILED
                }
                is CodingOutcome.StepLimit -> {
                    terminal.println(terminal.style(Style.YELLOW, "Stopped after ${outcome.steps} steps without finishing. Say \"continue\" to carry on."))
                    Outcome.FAILED
                }
            }
        }
    }

    /** Draws what the agent does: its words as it writes them, each tool it uses, and what came of it. */
    private inner class TerminalView : CodingListener {
        private var progress: Progress = Progress.None
        private var midLine = false
        private var wroteText = false

        private var promptTokens = 0L

        override fun onPrompt(estimatedTokens: Int) { promptTokens = estimatedTokens.toLong() }

        override fun onGenerating(step: Int) {
            wroteText = false
            progress = terminal.progress("Working").also { it.context(promptTokens) }
        }

        override fun onTokens(count: Int) = progress.update(count.toLong())

        override fun onText(text: String) {
            if (!wroteText) {
                if (text.isBlank()) return
                progress.close() // the live bar gives way to the text
                wroteText = true
                terminal.print(terminal.style(Style.BOLD, "● ") + text.trimStart())
            } else {
                terminal.print(text)
            }
            midLine = !text.endsWith("\n")
        }

        override fun onGenerated(step: Int) {
            progress.close()
            progress = Progress.None
            endLine()
        }

        override fun onToolCall(call: ToolCall) {
            endLine()
            val (label, arg) = ToolDisplay.describe(call)
            terminal.println(terminal.style(Style.CYAN, "● $label") + if (arg.isNotBlank()) terminal.style(Style.DIM, "($arg)") else "")
        }

        override fun onToolResult(call: ToolCall, result: ToolResult) {
            if (call.name == "todo_write" && result.success) { showTodos(); return }
            val line = "  ⎿ " + ToolDisplay.summarize(call, result)
            terminal.println(if (result.success) terminal.style(Style.DIM, line) else terminal.style(Style.RED, line))
        }

        override fun onNotice(message: String) {
            endLine()
            terminal.println(terminal.style(Style.DIM, "· $message"))
        }

        private fun showTodos() {
            todos.items.forEach {
                val (mark, style) = when (it.state) {
                    TodoState.DONE -> "☒" to Style.DIM
                    TodoState.IN_PROGRESS -> "◐" to Style.CYAN
                    TodoState.PENDING -> "☐" to null
                }
                val line = "  $mark ${it.text}"
                terminal.println(if (style != null) terminal.style(style, line) else line)
            }
        }

        private fun endLine() {
            if (midLine) { terminal.println(); midLine = false }
        }

        fun finish() {
            progress.close()
            endLine()
        }
    }

    /** Shows a proposed edit as a diff and asks whether to apply it. */
    private fun reviewEdit(proposal: EditProposal): Boolean {
        terminal.println(colorize(Diff.unified(proposal.filePath, proposal.oldContent, proposal.newContent)))
        return permissions.confirm(PermissionRequest(PermissionKind.EDIT, "Apply this change to ${proposal.filePath}?")) != Decision.DENY
    }

    private fun colorize(diff: String) = diff.lines().joinToString("\n") { line ->
        when {
            line.startsWith("+++") || line.startsWith("---") -> terminal.style(Style.BOLD, line)
            line.startsWith("+") -> terminal.style(Style.GREEN, line)
            line.startsWith("-") -> terminal.style(Style.RED, line)
            line.startsWith("@@") -> terminal.style(Style.CYAN, line)
            else -> line
        }
    }

    private fun interactive(session: Session, backend: BackendHandle): Int {
        terminal.println(terminal.style(Style.BOLD, "Llamatik Code") + terminal.style(Style.DIM, " — ${backend.description}"))
        if (options.autoNotes.isNotEmpty()) {
            val c = backend.config
            terminal.println(terminal.style(Style.DIM, "Tuned for this machine: context ${c.contextLength / 1024}K · ${c.numThreads} threads · batch ${c.batchSize}   (/config for details, --no-auto to turn off)"))
        }
        options.configWarnings.forEach { terminal.println(terminal.style(Style.YELLOW, "warning: $it")) }
        terminal.println(terminal.style(Style.DIM, "Project: ${options.workDir}   /help for commands, @path to attach a file, !cmd to run a command, #note to remember something, /exit to quit"))
        terminal.setCompletions(::complete)
        if (options.resume) resumeLatest(session)
        while (true) {
            val line = terminal.readLine(terminal.style(Style.GREEN, if (planMode) "\n[plan] > " else "\n> ")) ?: return 0
            val text = line.trim()
            when {
                text.isEmpty() -> continue
                text == "/exit" || text == "/quit" || text == "exit" || text == "quit" -> return 0
                text.startsWith("!") -> runShell(session, text.drop(1).trim())
                text.startsWith("#") -> remember(text.trimStart('#').trim())
                text.startsWith("/") -> slash(text, session, backend)
                else -> session.runTask(text)
            }
        }
    }

    // ── Slash commands ───────────────────────────────────────────────────────

    private fun slash(text: String, session: Session, backend: BackendHandle) {
        val name = text.drop(1).substringBefore(' ').lowercase()
        val args = text.substringAfter(' ', "").trim()
        when (name) {
            "help" -> terminal.println(helpText())
            "config" -> terminal.println(describeSettings(backend))
            "context" -> terminal.println(ContextView.render(session.agent.contextUsage(session.chat, backend.config), backend.description, terminal))
            "clear" -> { session.chat = ChatSession(); todos.clear(); terminal.println(terminal.style(Style.DIM, "Conversation cleared.")) }
            "compact" -> compact(session, backend, args)
            "resume" -> resume(session, args)
            "undo" -> undo(session)
            "plan" -> {
                planMode = !planMode
                terminal.println(if (planMode) "Plan mode ON: the agent can read and search but cannot edit files or run commands. Ask for a plan, then /plan again to let it work."
                else "Plan mode off.")
            }
            "init" -> session.runTask(AgentPrompts.INIT)
            "diff" -> diff(session)
            "status" -> status(session)
            "commit" -> commit(session, backend)
            "permissions" -> permissionsCommand(args)
            "memory" -> showMemory()
            "yes" -> {
                permissions.autoApprove = !permissions.autoApprove
                terminal.println("Auto-approve is ${if (permissions.autoApprove) "ON" else "off"}.")
            }
            else -> {
                val custom = customCommands.all()[name]
                if (custom != null) session.runTask(customCommands.prompt(custom, args))
                else terminal.println("Unknown command: $text (try /help)")
            }
        }
    }

    private fun helpText(): String {
        val custom = customCommands.all().values.joinToString("") { "\n  /${it.name.padEnd(12)} ${it.description}" }
        return CliArgs.HELP + if (custom.isEmpty()) "" else "\n\nYour commands (.llamatik/commands):$custom"
    }

    /** Runs [block] with Ctrl-C wired to it and a status line; prints the error and returns null when it fails. */
    private fun <T> working(label: String, block: (RunControl) -> T): T? {
        val control = RunControl()
        current.set(control)
        val progress = terminal.progress(label)
        return try {
            block(control)
        } catch (e: Exception) {
            progress.close()
            terminal.error(terminal.style(Style.RED, "error: ${e.message ?: e.javaClass.simpleName}"))
            null
        } finally {
            progress.close()
            current.set(null)
        }
    }

    private fun compact(session: Session, backend: BackendHandle, focus: String) {
        val result = working("Compacting") { session.agent.compact(session.chat, backend.config, focus, it) } ?: return
        store.save(session.chat)
        terminal.println(terminal.style(Style.DIM, "Compacted the conversation: about ${result.tokensBefore} → ${result.tokensAfter} tokens."))
    }

    private fun resumeLatest(session: Session) {
        val latest = store.list().firstOrNull()
        if (latest == null) { terminal.println(terminal.style(Style.DIM, "No earlier conversation to continue in this project.")); return }
        load(session, latest.id)
    }

    private fun resume(session: Session, args: String) {
        val saved = store.list()
        if (saved.isEmpty()) { terminal.println("No saved conversations for this project yet."); return }
        val pick = args.toIntOrNull()
        if (pick == null) {
            val now = System.currentTimeMillis()
            saved.take(10).forEachIndexed { i, s -> terminal.println("${(i + 1).toString().padStart(2)}. ${s.title}  " + terminal.style(Style.DIM, "(${s.messages} messages, ${ago(now - s.updated)})")) }
            terminal.println(terminal.style(Style.DIM, "Type /resume <number> to continue one."))
            return
        }
        val chosen = saved.take(10).getOrNull(pick - 1)
        if (chosen == null) terminal.println("No conversation number $pick (try /resume).") else load(session, chosen.id)
    }

    private fun load(session: Session, id: String) {
        val chat = store.load(id)
        if (chat == null) { terminal.println("That conversation could not be read."); return }
        session.chat = chat
        todos.clear()
        terminal.println(terminal.style(Style.DIM, "Resumed \"${chat.title}\" (${chat.messages.size} messages)."))
    }

    private fun undo(session: Session) {
        if (!journal.canUndo()) { terminal.println("No edits to undo."); return }
        val paths = journal.pendingPaths()
        val ok = permissions.confirm(PermissionRequest(PermissionKind.OTHER, "Undo the changes to ${paths.joinToString(", ")}?"))
        if (ok == Decision.DENY) { terminal.println("Nothing undone."); return }
        val restored = try { journal.undoLastTurn(session.env) } catch (e: Exception) {
            terminal.error(terminal.style(Style.RED, "error: could not undo: ${e.message}")); return
        }
        restored.forEach { terminal.println(terminal.style(Style.DIM, "  ⎿ restored $it")) }
        terminal.println("Undid the edits of the last task. (Changes made by commands are not undone.)")
        if (session.chat.messages.isNotEmpty()) {
            session.chat.messages += ChatMessage(role = ChatRole.USER, content = "The user undid your last edits: ${restored.joinToString(", ")} are back to how they were before. Do not assume those changes exist.")
            session.chat.messages += ChatMessage(role = ChatRole.ASSISTANT, content = "Understood.")
            store.save(session.chat)
        }
    }

    private fun diff(session: Session) {
        val git = session.env.git
        if (!git.isGitRepo()) { terminal.println("This project is not a git repository."); return }
        val unstaged = git.diff(staged = false, maxChars = DIFF_MAX_CHARS).trimEnd()
        val staged = git.diff(staged = true, maxChars = DIFF_MAX_CHARS).trimEnd()
        val untracked = git.status().untracked
        if (unstaged.isEmpty() && staged.isEmpty() && untracked.isEmpty()) { terminal.println("No changes."); return }
        if (staged.isNotEmpty()) { terminal.println(terminal.style(Style.BOLD, "Staged changes")); terminal.println(colorize(staged)) }
        if (unstaged.isNotEmpty()) { terminal.println(terminal.style(Style.BOLD, "Unstaged changes")); terminal.println(colorize(unstaged)) }
        if (untracked.isNotEmpty()) terminal.println(terminal.style(Style.DIM, "Untracked: ${untracked.joinToString(", ")}"))
    }

    private fun status(session: Session) {
        val st = session.env.git.status()
        if (!st.isGitRepo) { terminal.println("This project is not a git repository."); return }
        terminal.println(terminal.style(Style.BOLD, "On branch ${st.branch}"))
        fun section(title: String, files: List<String>, style: Style) {
            if (files.isEmpty()) return
            terminal.println("$title:")
            files.forEach { terminal.println(terminal.style(style, "  $it")) }
        }
        section("Staged", st.staged, Style.GREEN)
        section("Modified", st.unstaged, Style.RED)
        section("Untracked", st.untracked, Style.RED)
        if (st.staged.isEmpty() && st.unstaged.isEmpty() && st.untracked.isEmpty()) terminal.println("Nothing to commit, working tree clean.")
    }

    private fun commit(session: Session, backend: BackendHandle) {
        val git = session.env.git
        val st = git.status()
        if (!st.isGitRepo) { terminal.println("This project is not a git repository."); return }
        if (st.staged.isEmpty() && st.unstaged.isEmpty() && st.untracked.isEmpty()) { terminal.println("Nothing to commit."); return }
        val message = working("Writing the commit message") { CommitMessages.draft(session.agent, git, backend.config, it) } ?: return
        if (message.isBlank()) { terminal.error(terminal.style(Style.RED, "error: the model wrote no commit message")); return }
        terminal.println(terminal.style(Style.BOLD, "Commit message:"))
        terminal.println(message)
        val stagedOnly = st.staged.isNotEmpty()
        val what = if (stagedOnly) "the ${st.staged.size} staged file(s)" else "all ${(st.unstaged + st.untracked).distinct().size} changed file(s)"
        if (permissions.confirm(PermissionRequest(PermissionKind.OTHER, "Commit $what with this message?")) == Decision.DENY) {
            terminal.println("Not committed."); return
        }
        if (!stagedOnly) {
            val added = Processes.run(listOf("git", "add", "-A"), options.workDir)
            if (added.exitCode != 0) { terminal.error(terminal.style(Style.RED, "error: git add failed: ${added.output.trim()}")); return }
        }
        val done = Processes.run(listOf("git", "commit", "-F", "-"), options.workDir, input = message + "\n")
        if (done.exitCode == 0) terminal.println(terminal.style(Style.DIM, done.output.lineSequence().firstOrNull().orEmpty()))
        else terminal.error(terminal.style(Style.RED, "error: git commit failed: ${done.output.trim()}"))
    }


    private fun permissionsCommand(args: String) {
        val rules = PermissionRules(projectState.resolve("permissions.txt"))
        val parts = args.split(Regex("\\s+"), limit = 2)
        when (parts[0].lowercase()) {
            "remove", "rm" -> {
                val n = parts.getOrNull(1)?.trim()?.toIntOrNull()
                terminal.println(if (n != null && rules.remove(n - 1)) "Removed rule $n." else "Say which rule: /permissions remove <number>.")
            }
            "add" -> {
                val command = parts.getOrNull(1)?.trim().orEmpty()
                if (command.isEmpty()) terminal.println("Say what to allow: /permissions add ./gradlew test   (end with * to allow anything starting with it)")
                else { rules.add(command); terminal.println("Always allowed in this project: $command") }
            }
            else -> {
                terminal.println("Auto-approve: ${if (permissions.autoApprove) "ON" else "off"} (/yes toggles it)")
                val all = rules.commands()
                if (all.isEmpty()) terminal.println("No saved rules. Answer p when asked to run a command to always allow it here, or /permissions add <command>.")
                else {
                    terminal.println("Commands always allowed in this project (${rules.path}):")
                    all.forEachIndexed { i, c -> terminal.println("${(i + 1).toString().padStart(2)}. $c") }
                }
            }
        }
    }

    private fun remember(note: String) {
        if (note.isEmpty()) { terminal.println("Type # followed by a note to remember, e.g. #tests run with ./gradlew test"); return }
        val file = projectState.resolve("memory.md")
        runCatching {
            Files.createDirectories(projectState)
            Files.writeString(file, "- $note\n", java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND)
        }.onSuccess { terminal.println(terminal.style(Style.DIM, "· Remembered in .llamatik/memory.md (used from the next message on)")) }
            .onFailure { terminal.error(terminal.style(Style.RED, "error: could not save the note: ${it.message}")) }
    }

    private fun showMemory() {
        val text = runCatching { Files.readString(projectState.resolve("memory.md")) }.getOrNull()?.trim()
        terminal.println(if (text.isNullOrEmpty()) "No notes yet. Type # followed by a note to remember something about this project." else "Notes (${projectState.resolve("memory.md")}):\n$text")
    }

    /** `!command`: the user's own command, run in the project; its output also goes into the conversation. */
    private fun runShell(session: Session, command: String) {
        if (command.isEmpty()) { terminal.println("Type ! followed by a command, e.g. !git log --oneline -5"); return }
        val result = Processes.shell(command, options.workDir)
        val output = result.output.trimEnd()
        if (output.isNotEmpty()) terminal.println(output)
        if (result.timedOut) terminal.println(terminal.style(Style.YELLOW, "Stopped: the command ran for more than 2 minutes."))
        else if (result.exitCode != 0) terminal.println(terminal.style(Style.DIM, "exit code ${result.exitCode}"))
        session.chat.messages += ChatMessage(role = ChatRole.USER,
            content = "I ran `$command` in the terminal (exit code ${result.exitCode}):\n" + output.take(SHELL_OUTPUT_CHARS) + if (output.length > SHELL_OUTPUT_CHARS) "\n[… cut]" else "")
        session.chat.messages += ChatMessage(role = ChatRole.ASSISTANT, content = "Noted.")
    }

    /** Tab completion: slash commands at the start of the line, project files after `@`. */
    private fun complete(word: String, first: Boolean): List<String> = when {
        first && word.startsWith("/") ->
            (BUILTIN_COMMANDS + customCommands.all().keys).distinct().sorted().map { "/$it" }.filter { it.startsWith(word.lowercase()) }
        word.startsWith("@") -> FileCompletion.complete(options.workDir, word, options.ignoredDirs)
        else -> emptyList()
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

    /** What the session runs with, and where each setting can be changed. */
    private fun describeSettings(backend: BackendHandle): String {
        val c = backend.config
        val l = options.limits
        val files = if (options.configFiles.isEmpty()) "none (create ~/.llamatik/settings.json or <project>/.llamatik/settings.json)" else options.configFiles.joinToString(", ")
        return listOf(
            "Settings files: $files",
            "inference: temperature=${c.temperature} maxTokens=${c.maxTokens} contextSize=${c.contextLength} batchSize=${c.batchSize} " +
                "topP=${c.topP} topK=${c.topK} repeatPenalty=${c.repeatPenalty} threads=${c.numThreads} gpuLayers=${c.gpuLayers} " +
                "flashAttention=${c.flashAttention} useMmap=${c.useMmap}",
            "agent: maxSteps=${l.maxSteps} maxToolCallsPerStep=${l.maxToolCallsPerStep} temperature(cap)=${l.temperatureCap} " +
                "charsPerToken=${l.charsPerToken} thinking=${l.thinking} maxResultChars=${l.maxResultChars} outputReserveShare=${l.outputReserveShare}",
            "auto-approve: ${permissions.autoApprove}",
            "skipped directories: ${(com.llamatik.agent.core.host.WorkspacePolicy.ALWAYS_IGNORED_DIRS + options.ignoredDirs).sorted().joinToString(", ")}",
            if (options.autoNotes.isEmpty()) "machine tuning: off (settings, flags, or a server decide)"
            else "machine tuning: " + options.autoNotes.joinToString("; "),
        ).joinToString("\n")
    }

    companion object {
        const val VERSION = "0.1.0"
        private const val DIFF_MAX_CHARS = 200_000
        private const val SHELL_OUTPUT_CHARS = 4_000
        val BUILTIN_COMMANDS = listOf("help", "config", "context", "clear", "compact", "resume", "undo", "plan", "init", "diff", "status", "commit", "permissions", "memory", "yes", "exit")
    }
}
