package com.llamatik.cli

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.llamatik.agent.backends.BackendHandle
import com.llamatik.agent.backends.LazyBackend
import com.llamatik.agent.backends.session.SessionStore
import com.llamatik.agent.core.agent.AgentProfiles
import com.llamatik.agent.core.agent.EditChecks
import com.llamatik.agent.core.host.Processes
import com.llamatik.agent.core.host.Sandbox
import com.llamatik.agent.core.session.ApprovalMode
import com.llamatik.agent.core.session.CommandHost
import com.llamatik.agent.core.session.CommandResult
import com.llamatik.agent.core.session.SessionCommands
import com.llamatik.agent.core.session.StatsRecorder
import com.llamatik.agent.core.session.WorkAgents
import com.llamatik.agent.core.session.WorkState
import com.llamatik.agent.core.agent.CodingAgent
import com.llamatik.agent.core.agent.CodingListener
import com.llamatik.agent.core.agent.CodingOutcome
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
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

/**
 * The terminal session: reads tasks, runs the shared [AgentLoop] on the chosen backend, shows what the
 * agent does and asks before it changes anything.
 */
class CliApp(
    private val options: CliOptions,
    rawTerminal: Terminal,
    /** Where conversations, your own commands and roles live (`~/.llamatik`). */
    private val stateDir: Path = Path.of(System.getProperty("user.home"), ".llamatik"),
    /** Builds the second model used for planning; only called when the first plan is made. */
    private val plannerFactory: (() -> BackendHandle)? = null,
    private val backendFactory: () -> BackendHandle,
) {
    /** Where people-readable output goes: stdout, or stderr when stdout carries JSON. */
    private val terminal: Terminal = if (options.outputJson) StderrTerminal(rawTerminal) else rawTerminal
    private val rawTerminal = rawTerminal

    private val projectState: Path = options.workDir.resolve(".llamatik")
    private val permissions = TerminalPermissionPrompt(terminal, options.yes, PermissionRules(projectState.resolve("permissions.txt")))
    private val current = AtomicReference<RunControl?>(null)
    private val state = WorkState()
    private val store = SessionStore(stateDir, options.workDir)
    private val customCommands = CustomCommands(listOf(stateDir.resolve("commands"), projectState.resolve("commands")))
    private val profiles = AgentProfiles(listOf(stateDir.resolve("agents"), projectState.resolve("agents")))
    private val planner: Lazy<BackendHandle>? = plannerFactory?.let { lazy(it) }
    @Volatile private var window = 0L

    init {
        state.onModeChange {
            permissions.autoApprove = it == ApprovalMode.AUTO
            permissions.acceptEdits = it == ApprovalMode.EDITS
        }
        state.initMode(if (options.yes) ApprovalMode.AUTO else if (options.acceptEdits) ApprovalMode.EDITS else ApprovalMode.ASK)
    }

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
        try {
            backend.use { handle ->
                val env = AgentEnvironment.headless(options.workDir, permissions, userIgnoredDirs = { options.ignoredDirs }, sandbox = options.sandbox)
                if (options.sandbox && Sandbox.wrapper(env.files.rootPath, System.getProperty("user.home")) == null) {
                    terminal.println(terminal.style(Style.YELLOW, "warning: the sandbox is on but this system cannot provide one, so the agent's commands will be refused."))
                }
                val agent = WorkAgents.create(
                    backend = if (options.debug) DebugBackend(handle.backend, terminal) else handle.backend,
                    env = env,
                    state = state,
                    sources = FilePromptSources(env, "terminal", options.aggressive, options.limits.instructionChars),
                    limits = options.limits,
                    permissions = permissions,
                    review = ::reviewEdit,
                    checks = if (options.checks.isEmpty()) null else EditChecks(options.checks, env, options.checkTimeoutSeconds * 1000L),
                    planBackend = planner?.let { LazyBackend(it) },
                )
                val host = object : CommandHost {
                    override fun confirm(request: PermissionRequest) = permissions.confirm(request) != Decision.DENY
                    override fun busy(label: String): AutoCloseable = terminal.progress(label)
                }
                val commands = SessionCommands(
                    agent = agent, env = env, state = state, host = host, config = { handle.config }, storage = store,
                    customCommands = customCommands, profiles = profiles, rules = PermissionRules(projectState.resolve("permissions.txt")),
                    hasPlanner = planner != null,
                )
                val session = Session(agent, handle, env, commands)
                return if (options.prompt != null) {
                    if (session.runTask(withPipedInput(options.prompt, handle)) == Outcome.OK) 0 else 1
                } else {
                    interactive(session, handle)
                }
            }
        } finally {
            planner?.let { if (it.isInitialized()) runCatching { it.value.close() } }
        }
    }

    /** The prompt with what was piped in, shortened to what the context can hold. */
    private fun withPipedInput(prompt: String, handle: BackendHandle): String {
        val piped = options.stdin?.takeIf { it.isNotBlank() } ?: return prompt
        val room = (handle.config.contextLength * options.limits.charsPerToken * 0.4).toInt().coerceAtLeast(2_000)
        val text = if (piped.length > room) piped.take(room) + "\n[… cut to fit the context]" else piped
        return "$prompt\n\n<stdin>\n$text\n</stdin>"
    }

    private enum class Outcome { OK, FAILED, CANCELLED }

    private inner class Session(val agent: CodingAgent, val handle: BackendHandle, val env: AgentEnvironment, val commands: SessionCommands) {
        /** Runs a slash command with Ctrl-C wired to it (the ones that ask the model can be stopped). */
        fun command(text: String): CommandResult {
            val control = RunControl()
            current.set(control)
            try { return commands.run(text, control) } finally { current.set(null) }
        }

        fun runTask(prompt: String): Outcome {
            state.beginTask()
            val control = RunControl()
            val json = if (options.outputJson) JsonView() else null
            val view = if (json == null) TerminalView() else null
            val listener = StatsRecorder(state.stats, json ?: view!!)
            current.set(control)
            val steering = if (options.prompt == null) terminal.steering(control::steer, control::cancel) else AutoCloseable {}
            val started = System.nanoTime()
            var failure: String? = null
            val outcome = try {
                val planning = state.planMode && planner != null
                val config = if (planning) planner!!.value.config else handle.config
                if (planning) terminal.println(terminal.style(Style.DIM, "· planning with ${planner!!.value.description}"))
                window = config.contextLength.toLong()
                agent.run(state.chat, prompt, config, listener, control)
            } catch (e: Exception) {
                // One broken task must not end the session (and the conversation with it).
                CodingOutcome.Failed("${e.javaClass.simpleName}: ${e.message ?: "unexpected failure"}")
            } finally {
                steering.close()
                current.set(null)
                view?.finish()
                state.stats.taskEnded(System.nanoTime() - started)
                if (options.prompt == null) store.save(state.chat)
            }
            val result = when (outcome) {
                CodingOutcome.Done -> Outcome.OK
                CodingOutcome.Cancelled -> {
                    terminal.println(terminal.style(Style.YELLOW, "Cancelled."))
                    Outcome.CANCELLED
                }
                is CodingOutcome.Failed -> {
                    failure = outcome.message
                    terminal.error(terminal.style(Style.RED, "error: ${outcome.message}"))
                    Outcome.FAILED
                }
                is CodingOutcome.StepLimit -> {
                    failure = "Stopped after ${outcome.steps} steps without finishing."
                    terminal.println(terminal.style(Style.YELLOW, "Stopped after ${outcome.steps} steps without finishing. Say \"continue\" to carry on."))
                    Outcome.FAILED
                }
            }
            json?.let { rawTerminal.println(it.render(result, failure, state.chat)) }
            val queued = control.drainSteering()
            if (queued.isNotEmpty() && options.prompt == null) {
                if (result == Outcome.OK) {
                    terminal.println(terminal.style(Style.DIM, "· Now running what you typed while it worked"))
                    return runTask(queued.joinToString("\n"))
                }
                terminal.println(terminal.style(Style.DIM, "· Not sent: ${queued.joinToString(" / ")}"))
            }
            return result
        }
    }

    /** `--output-format json`: collects what happened and renders it as one JSON document. */
    private inner class JsonView : CodingListener {
        private val calls = JsonArray()
        private val edits = linkedSetOf<String>()
        private val checks = JsonArray()

        override fun onToolResult(call: ToolCall, result: ToolResult) {
            calls.add(JsonObject().apply {
                addProperty("tool", call.name)
                add("arguments", JsonObject().also { o -> call.arguments.forEach { (k, v) -> o.addProperty(k, v.take(500)) } })
                addProperty("success", result.success)
                addProperty("summary", ToolDisplay.summarize(call, result))
            })
            if (result.success && call.name in setOf("replace_in_file", "write_file", "create_file") && !result.content.startsWith("No change")) {
                call.arguments["path"]?.let { edits += it }
            }
        }

        override fun onChecks(report: EditChecks.Report) {
            checks.add(JsonObject().apply { addProperty("ok", report.ok); addProperty("summary", report.summary) })
        }

        fun render(result: Outcome, error: String?, chat: ChatSession): String = JsonObject().apply {
            addProperty("success", result == Outcome.OK)
            addProperty("outcome", result.name.lowercase())
            error?.let { addProperty("error", it) }
            addProperty("result", chat.messages.lastOrNull { it.role == ChatRole.ASSISTANT }?.content.orEmpty())
            add("toolCalls", calls)
            add("editedFiles", JsonArray().also { a -> edits.forEach(a::add) })
            add("checks", checks)
            add("usage", JsonObject().apply {
                addProperty("requests", state.stats.requests)
                addProperty("promptTokensEstimate", state.stats.promptTokens)
                addProperty("generatedTokens", state.stats.generatedTokens)
                addProperty("tokensPerSecond", Math.round(state.stats.tokensPerSecond * 10) / 10.0)
                addProperty("seconds", Math.round(state.stats.seconds * 10) / 10.0)
            })
        }.toString()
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
            progress = terminal.progress("Working").also { it.context(promptTokens, window) }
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

        override fun onChecks(report: EditChecks.Report) {
            val lines = report.summary.lines().filter { it.isNotBlank() }
            if (report.ok) { terminal.println(terminal.style(Style.DIM, "  ⎿ checks passed (${report.commands.joinToString(", ")})")); return }
            terminal.println(terminal.style(Style.RED, "  ⎿ checks failed"))
            lines.take(8).forEach { terminal.println(terminal.style(Style.DIM, "    $it")) }
        }

        private fun showTodos() {
            state.todos.items.forEach {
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
        if (options.resume) terminal.println(terminal.style(Style.DIM, session.commands.resumeLatest().text))
        while (true) {
            val line = terminal.readLine(terminal.style(Style.GREEN, promptText())) ?: return 0
            val text = line.trim()
            when {
                text.isEmpty() -> continue
                text == "/exit" || text == "/quit" || text == "exit" || text == "quit" -> return 0
                text.startsWith("!") -> runShell(session, text.drop(1).trim())
                text.startsWith("#") -> terminal.println(terminal.style(Style.DIM, session.commands.remember(text.trimStart('#').trim()).text))
                text.startsWith("/") -> slash(text, session, backend)
                else -> session.runTask(text)
            }
        }
    }

    private fun promptText(): String {
        val tags = listOfNotNull(state.mode.label, state.profile?.name)
        return "\n" + (if (tags.isEmpty()) "" else tags.joinToString(" ", "[", "] ")) + "> "
    }

    // ── Slash commands ───────────────────────────────────────────────────────

    private fun slash(text: String, session: Session, backend: BackendHandle) {
        when (text.drop(1).substringBefore(' ').lowercase()) {
            "help" -> terminal.println(helpText())
            "config" -> terminal.println(describeSettings(backend))
            "context" -> terminal.println(ContextView.render(session.agent.contextUsage(state.chat, backend.config), backend.description, terminal))
            else -> {
                val result = session.command(text)
                when {
                    !result.handled -> terminal.println("Unknown command: $text (try /help)")
                    result.error -> terminal.error(terminal.style(Style.RED, "error: ${result.text}"))
                    else -> {
                        if (result.text.isNotEmpty()) terminal.println(if (text.startsWith("/diff")) colorize(result.text) else result.text)
                        result.prompt?.let { session.runTask(it) }
                    }
                }
            }
        }
    }

    private fun helpText(): String {
        val custom = customCommands.all().values.joinToString("") { "\n  /${it.name.padEnd(12)} ${it.description}" }
        return CliArgs.HELP + if (custom.isEmpty()) "" else "\n\nYour commands (.llamatik/commands):$custom"
    }

    /** `!command`: the user's own command, run in the project; its output also goes into the conversation. */
    private fun runShell(session: Session, command: String) {
        if (command.isEmpty()) { terminal.println("Type ! followed by a command, e.g. !git log --oneline -5"); return }
        val result = Processes.shell(command, options.workDir)
        val output = result.output.trimEnd()
        if (output.isNotEmpty()) terminal.println(output)
        if (result.timedOut) terminal.println(terminal.style(Style.YELLOW, "Stopped: the command ran for more than 2 minutes."))
        else if (result.exitCode != 0) terminal.println(terminal.style(Style.DIM, "exit code ${result.exitCode}"))
        state.chat.messages += ChatMessage(role = ChatRole.USER,
            content = "I ran `$command` in the terminal (exit code ${result.exitCode}):\n" + output.take(SHELL_OUTPUT_CHARS) + if (output.length > SHELL_OUTPUT_CHARS) "\n[… cut]" else "")
        state.chat.messages += ChatMessage(role = ChatRole.ASSISTANT, content = "Noted.")
    }

    /** Tab completion: slash commands at the start of the line, project files after `@`. */
    private fun complete(word: String, first: Boolean): List<String> = when {
        first && word.startsWith("/") ->
            (BUILTIN_COMMANDS + customCommands.all().keys).distinct().sorted().map { "/$it" }.filter { it.startsWith(word.lowercase()) }
        word.startsWith("@") -> FileCompletion.complete(options.workDir, word, options.ignoredDirs)
        else -> emptyList()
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
            "mode: ${state.mode.name.lowercase()} (auto-approve: ${permissions.autoApprove}, accept edits: ${permissions.acceptEdits})",
            "checks after edits: ${if (options.checks.isEmpty()) "none (hooks.afterEdit or --check)" else options.checks.joinToString("; ")}",
            "sandbox: ${if (options.sandbox) "on" else "off"}   planner: ${options.plannerModel ?: options.plannerServer ?: "none (the main model plans)"}   project map: ${options.limits.repoMapChars} chars   instructions: ${options.limits.instructionChars} chars   auto-compact at: ${options.limits.autoCompactAt}",
            "skipped directories: ${(com.llamatik.agent.core.host.WorkspacePolicy.ALWAYS_IGNORED_DIRS + options.ignoredDirs).sorted().joinToString(", ")}",
            if (options.autoNotes.isEmpty()) "machine tuning: off (settings, flags, or a server decide)"
            else "machine tuning: " + options.autoNotes.joinToString("; "),
        ).joinToString("\n")
    }

    companion object {
        const val VERSION = "0.1.0"
        private const val SHELL_OUTPUT_CHARS = 4_000
        val BUILTIN_COMMANDS = listOf("help", "config", "exit") + SessionCommands.BUILT_IN.map { it.name }
    }
}
