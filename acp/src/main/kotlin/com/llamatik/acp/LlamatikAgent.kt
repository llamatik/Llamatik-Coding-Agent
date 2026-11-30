package com.llamatik.acp

import com.agentclientprotocol.agent.AgentInfo
import com.agentclientprotocol.agent.AgentSession
import com.agentclientprotocol.agent.AgentSupport
import com.agentclientprotocol.agent.client
import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.client.ClientInfo
import com.agentclientprotocol.common.ClientSessionOperations
import com.agentclientprotocol.common.Event
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.model.AgentCapabilities
import com.agentclientprotocol.model.AvailableCommand
import com.agentclientprotocol.model.AvailableCommandInput
import com.agentclientprotocol.model.ClientCapabilities
import com.agentclientprotocol.model.ContentBlock
import com.agentclientprotocol.model.EmbeddedResourceResource
import com.agentclientprotocol.model.Implementation
import com.agentclientprotocol.model.PermissionOption
import com.agentclientprotocol.model.PermissionOptionId
import com.agentclientprotocol.model.PermissionOptionKind
import com.agentclientprotocol.model.PlanEntry
import com.agentclientprotocol.model.PlanEntryPriority
import com.agentclientprotocol.model.PlanEntryStatus
import com.agentclientprotocol.model.PromptCapabilities
import com.agentclientprotocol.model.PromptResponse
import com.agentclientprotocol.model.RequestPermissionOutcome
import com.agentclientprotocol.model.SessionCapabilities
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionListCapabilities
import com.agentclientprotocol.model.SessionMode
import com.agentclientprotocol.model.SessionModeId
import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.model.SetSessionModeResponse
import com.agentclientprotocol.model.StopReason
import com.agentclientprotocol.model.ToolCallContent
import com.agentclientprotocol.model.ToolCallId
import com.agentclientprotocol.model.ToolCallLocation
import com.agentclientprotocol.model.ToolCallStatus
import com.agentclientprotocol.model.ToolKind
import com.llamatik.agent.backends.BackendHandle
import com.llamatik.agent.backends.LazyBackend
import com.llamatik.agent.backends.session.SessionStore
import com.llamatik.agent.core.agent.AgentProfiles
import com.llamatik.agent.core.agent.CodingLimits
import com.llamatik.agent.core.agent.CodingListener
import com.llamatik.agent.core.agent.CodingOutcome
import com.llamatik.agent.core.agent.EditChecks
import com.llamatik.agent.core.agent.FilePromptSources
import com.llamatik.agent.core.agent.RunControl
import com.llamatik.agent.core.agent.TodoState
import com.llamatik.agent.core.commands.CustomCommands
import com.llamatik.agent.core.host.AgentEnvironment
import com.llamatik.agent.core.host.NioWorkspaceFiles
import com.llamatik.agent.core.host.PermissionRequest
import com.llamatik.agent.core.host.PermissionRules
import com.llamatik.agent.core.host.ProcessGitRunner
import com.llamatik.agent.core.host.ProcessShellRunner
import com.llamatik.agent.core.host.Sandbox
import com.llamatik.agent.core.host.ShellRunner
import com.llamatik.agent.core.model.ChatRole
import com.llamatik.agent.core.model.ChatSession
import com.llamatik.agent.core.model.EditProposal
import com.llamatik.agent.core.session.ApprovalMode
import com.llamatik.agent.core.session.CommandHost
import com.llamatik.agent.core.session.CommandInfo
import com.llamatik.agent.core.session.SessionCommands
import com.llamatik.agent.core.session.SessionStorage
import com.llamatik.agent.core.session.StatsRecorder
import com.llamatik.agent.core.session.WorkAgents
import com.llamatik.agent.core.session.WorkState
import com.llamatik.agent.core.tools.ToolCall
import com.llamatik.agent.core.tools.ToolResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import java.net.URI
import java.nio.file.Path
import java.time.Instant
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import com.agentclientprotocol.model.SessionInfo as AcpSessionInfo
import com.llamatik.agent.core.session.SessionInfo as SavedSession

/**
 * The ACP face of the Llamatik agent. The editor creates a session per project folder; each prompt runs the
 * shared [com.llamatik.agent.core.agent.CodingAgent], reporting its words, tools, checklist and checks back as
 * session updates and asking the editor's user before edits and commands. Modes, slash commands and saved
 * conversations come from the same shared session layer as the terminal's.
 *
 * @param backend produces the model backend on first use, so the editor handshake never waits for a
 *   model to load or a server to approve this device
 * @param plannerFactory the second model for plan mode, built the first time a plan is made
 */
class LlamatikAgent(
    private val options: AcpOptions,
    private val backend: () -> BackendHandle,
    plannerFactory: (() -> BackendHandle)? = null,
) : AgentSupport, AutoCloseable {
    @Volatile private var clientCapabilities = ClientCapabilities()
    private val backendHolder = lazy(LazyThreadSafetyMode.SYNCHRONIZED) { backend() }
    private val backendHandle by backendHolder
    private val planner: Lazy<BackendHandle>? = plannerFactory?.let { lazy(LazyThreadSafetyMode.SYNCHRONIZED, it) }

    /** Releases the models (if any was ever loaded). Safe to call more than once. */
    override fun close() {
        if (backendHolder.isInitialized()) backendHandle.close()
        planner?.let { if (it.isInitialized()) runCatching { it.value.close() } }
    }

    override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
        clientCapabilities = clientInfo.capabilities
        return AgentInfo(
            capabilities = AgentCapabilities(
                loadSession = true,
                promptCapabilities = PromptCapabilities(embeddedContext = true),
                sessionCapabilities = SessionCapabilities(list = SessionListCapabilities()),
            ),
            implementation = Implementation("llamatik", VERSION, "Llamatik Code"),
        )
    }

    private fun storeFor(cwd: Path): SessionStorage = SessionStore(options.stateDir, cwd)

    override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
        // Fails the session request (not the connection) with a readable message when no model is available.
        val handle = withContext(Dispatchers.IO) { backendHandle }
        val cwd = Path.of(sessionParameters.cwd)
        return LlamatikSession(SessionId(UUID.randomUUID().toString()), cwd, handle, options, clientCapabilities, planner, storeFor(cwd), restored = null)
    }

    override suspend fun loadSession(sessionId: SessionId, sessionParameters: SessionCreationParameters): AgentSession {
        val handle = withContext(Dispatchers.IO) { backendHandle }
        val cwd = Path.of(sessionParameters.cwd)
        val store = storeFor(cwd)
        val chat = withContext(Dispatchers.IO) { store.load(sessionId.value) } ?: throw IllegalArgumentException("No saved conversation ${sessionId.value} for ${sessionParameters.cwd}")
        return LlamatikSession(sessionId, cwd, handle, options, clientCapabilities, planner, store, chat)
    }

    @OptIn(UnstableApi::class)
    override suspend fun listSessions(cwd: String?, additionalDirectories: List<String>?, _meta: JsonElement?): Sequence<AcpSessionInfo> {
        val dir = cwd ?: return emptySequence()
        val saved = withContext(Dispatchers.IO) { storeFor(Path.of(dir)).list() }
        return saved.asSequence().map { AcpSessionInfo(SessionId(it.id), dir, it.title, Instant.ofEpochMilli(it.updated).toString()) }
    }

    companion object {
        const val VERSION = "0.1.0"
    }
}

internal class LlamatikSession(
    override val sessionId: SessionId,
    private val cwd: Path,
    private val backend: BackendHandle,
    private val options: AcpOptions,
    private val clientCapabilities: ClientCapabilities,
    private val planner: Lazy<BackendHandle>?,
    private val store: SessionStorage,
    restored: ChatSession?,
) : AgentSession {
    private val state = WorkState().also {
        it.chat = restored ?: ChatSession(id = sessionId.value)
        it.initMode(options.startMode())
    }
    private val rules = PermissionRules(cwd.resolve(".llamatik/permissions.txt"))
    private val customCommands = CustomCommands(listOf(options.stateDir.resolve("commands"), cwd.resolve(".llamatik/commands")))
    private val profiles = AgentProfiles(listOf(options.stateDir.resolve("agents"), cwd.resolve(".llamatik/agents")))
    @Volatile private var turn: RunControl? = null
    @Volatile private var emit: ((SessionUpdate) -> Unit)? = null

    init {
        // A mode changed from a slash command (/plan, /mode) is announced so the editor's picker follows.
        state.onModeChange { mode -> emit?.invoke(SessionUpdate.CurrentModeUpdate(SessionModeId(mode.id()))) }
    }

    // ── Modes ────────────────────────────────────────────────────────────────

    override val availableModes: List<SessionMode> = listOf(
        SessionMode(SessionModeId("ask"), "Ask", "Confirm every edit and command"),
        SessionMode(SessionModeId("edits"), "Accept edits", "Apply edits (the diff is still shown); confirm commands"),
        SessionMode(SessionModeId("plan"), "Plan", "Look and plan, but change nothing"),
        SessionMode(SessionModeId("auto"), "Auto", "Run edits and commands without asking"),
    )

    override val defaultMode: SessionModeId get() = SessionModeId(state.mode.id())

    override suspend fun setMode(modeId: SessionModeId, _meta: JsonElement?): SetSessionModeResponse {
        val mode = ApprovalMode.entries.firstOrNull { it.id() == modeId.value } ?: throw IllegalArgumentException("Unknown mode ${modeId.value}")
        state.setMode(mode)
        // The editor's picker follows what the agent says its mode is.
        runCatching { currentCoroutineContext().client.notify(SessionUpdate.CurrentModeUpdate(SessionModeId(mode.id()))) }
        return SetSessionModeResponse()
    }

    private fun ApprovalMode.id() = name.lowercase()

    // ── Opening a session ────────────────────────────────────────────────────

    override suspend fun postInitialize() {
        val client = currentCoroutineContext().client
        runCatching {
            client.notify(SessionUpdate.AvailableCommandsUpdate(commandCatalog().map {
                AvailableCommand(it.name, it.description, it.hint?.let { hint -> AvailableCommandInput.Unstructured(hint) })
            }))
        }
    }

    /** Shows the saved conversation again when the editor loads this session. */
    override suspend fun replayHistory() {
        val client = currentCoroutineContext().client
        for (message in state.chat.messages) {
            val text = message.content.substringBefore("\n\n[attached_file_context]\n")
            when (message.role) {
                ChatRole.USER -> client.notify(SessionUpdate.UserMessageChunk(ContentBlock.Text(text)))
                ChatRole.ASSISTANT -> client.notify(SessionUpdate.AgentMessageChunk(ContentBlock.Text(text)))
                else -> {}
            }
        }
    }

    private fun commandCatalog(): List<CommandInfo> =
        listOf(CommandInfo("help", "List the commands")) + SessionCommands.BUILT_IN + customCommands.all().values.map { CommandInfo(it.name, it.description, "arguments") }

    // ── Prompts ──────────────────────────────────────────────────────────────

    override suspend fun prompt(content: List<ContentBlock>, _meta: JsonElement?): Flow<Event> {
        val client = currentCoroutineContext().client
        return channelFlow {
            val send: (SessionUpdate) -> Unit = { trySend(Event.SessionUpdateEvent(it)) }
            runTurn(client, promptText(content), send)
            close()
        }.buffer(Channel.UNLIMITED)
    }

    override suspend fun cancel() {
        turn?.cancel()
    }

    private suspend fun ProducerScope<Event>.runTurn(client: ClientSessionOperations, promptText: String, send: (SessionUpdate) -> Unit) {
        val control = RunControl().also { turn = it }
        emit = send
        try {
            val disk = NioWorkspaceFiles(cwd)
            val files = AcpWorkspaceFiles(disk, client, clientCapabilities)
            val fallback: ShellRunner = if (options.sandbox) Sandbox.runner(disk.rootPath) else ProcessShellRunner()
            val shell = AcpShellRunner(client, clientCapabilities, fallback, useEditorTerminal = !options.sandbox)
            val permissions = AcpPermissionPrompt(client, state, rules)
            val env = AgentEnvironment(files, shell, ProcessGitRunner(files.rootPath), permissions)
            val view = AcpView(send)
            val agent = WorkAgents.create(
                backend = backend.backend,
                env = env,
                state = state,
                sources = FilePromptSources(env, "editor", options.aggressive),
                limits = CodingLimits(),
                permissions = permissions,
                review = { proposal -> reviewEdit(client, view, proposal, send) },
                checks = if (options.checks.isEmpty()) null else EditChecks(options.checks, env, options.checkTimeoutSeconds * 1000L),
                planBackend = planner?.let { LazyBackend(it) },
            )
            val host = object : CommandHost {
                override fun confirm(request: PermissionRequest) = permissions.confirm(request) != com.llamatik.agent.core.host.Decision.DENY
                override fun busy(label: String): AutoCloseable { send(SessionUpdate.AgentThoughtChunk(ContentBlock.Text("· $label…\n"))); return AutoCloseable {} }
            }
            val commands = SessionCommands(
                agent = agent, env = env, state = state, host = host, config = { backend.config }, storage = store,
                customCommands = customCommands, profiles = profiles, rules = rules, hasPlanner = planner != null,
            )

            var task = promptText.trim()
            if (task.startsWith("/")) {
                val result = withContext(Dispatchers.IO) { runCommand(task, commands, control) }
                if (control.cancelled) { trySend(Event.PromptResponseEvent(PromptResponse(StopReason.CANCELLED))); return }
                if (result.prompt == null) {
                    if (result.text.isNotBlank()) send(SessionUpdate.AgentMessageChunk(ContentBlock.Text(result.text)))
                    trySend(Event.PromptResponseEvent(PromptResponse(StopReason.END_TURN)))
                    return
                }
                task = result.prompt!! // /init and your own commands are tasks for the agent
            }

            state.beginTask()
            val config = if (state.planMode && planner != null) planner.value.config else backend.config
            val outcome = try {
                withContext(Dispatchers.IO) { agent.run(state.chat, task, config, StatsRecorder(state.stats, view), control) }
            } finally {
                store.save(state.chat)
            }
            when (outcome) {
                CodingOutcome.Done -> trySend(Event.PromptResponseEvent(PromptResponse(StopReason.END_TURN)))
                CodingOutcome.Cancelled -> trySend(Event.PromptResponseEvent(PromptResponse(StopReason.CANCELLED)))
                is CodingOutcome.Failed -> error(outcome.message)
                is CodingOutcome.StepLimit -> {
                    send(SessionUpdate.AgentMessageChunk(ContentBlock.Text("\n\nStopped after ${outcome.steps} steps without finishing. Say \"continue\" to carry on.")))
                    trySend(Event.PromptResponseEvent(PromptResponse(StopReason.MAX_TURN_REQUESTS)))
                }
            }
        } finally {
            turn = null
            emit = null
        }
    }

    /** A slash command as the message the editor shows (markdown). */
    private fun runCommand(input: String, commands: SessionCommands, control: RunControl): com.llamatik.agent.core.session.CommandResult {
        val name = input.drop(1).substringBefore(' ').lowercase()
        if (name == "help") {
            return com.llamatik.agent.core.session.CommandResult(commandCatalog().joinToString("\n") { "/${it.name}${it.hint?.let { h -> " <$h>" } ?: ""} — ${it.description}" })
        }
        val result = commands.run(input, control)
        return when {
            !result.handled -> com.llamatik.agent.core.session.CommandResult("Unknown command: /$name (try /help)")
            result.error -> com.llamatik.agent.core.session.CommandResult("Error: ${result.text}")
            name == "diff" && result.text.isNotBlank() -> com.llamatik.agent.core.session.CommandResult("```diff\n${result.text}\n```")
            else -> result
        }
    }

    /** Shows an edit as a diff on its tool call and asks, unless the mode already allows it. */
    private fun reviewEdit(client: ClientSessionOperations, view: AcpView, proposal: EditProposal, send: (SessionUpdate) -> Unit): Boolean {
        val id = view.currentTool ?: ToolCallId("edit-${editCounter.incrementAndGet()}")
        val absolute = cwd.resolve(proposal.filePath).normalize().toString()
        val diff = ToolCallContent.Diff(absolute, proposal.newContent, proposal.oldContent.ifEmpty { null })
        val title = "Edit ${proposal.filePath}"
        send(SessionUpdate.ToolCallUpdate(toolCallId = id, title = title, kind = ToolKind.EDIT, content = listOf(diff), locations = listOf(ToolCallLocation(absolute))))
        if (state.mode == ApprovalMode.AUTO || state.mode == ApprovalMode.EDITS) return true
        val response = blocking {
            client.requestPermissions(
                SessionUpdate.ToolCallUpdate(toolCallId = id, title = title, kind = ToolKind.EDIT, status = ToolCallStatus.PENDING, content = listOf(diff)),
                listOf(
                    PermissionOption(PermissionOptionId("allow"), "Apply", PermissionOptionKind.ALLOW_ONCE),
                    PermissionOption(PermissionOptionId("reject"), "Reject", PermissionOptionKind.REJECT_ONCE),
                ),
            )
        }
        return (response.outcome as? RequestPermissionOutcome.Selected)?.optionId?.value == "allow"
    }

    /** Turns what the agent does into session updates: its words, each tool, the checklist and the checks. */
    private inner class AcpView(private val send: (SessionUpdate) -> Unit) : CodingListener {
        private val ids = IdentityHashMap<ToolCall, ToolCallId>()
        private val counter = AtomicInteger()
        @Volatile var currentTool: ToolCallId? = null
        private var wroteBefore = false
        private var wroteNow = false

        override fun onGenerating(step: Int) { wroteNow = false }

        override fun onText(text: String) {
            if (!wroteNow) {
                if (text.isBlank()) return
                wroteNow = true
                // Words of an earlier step ("Let me look.") are set apart from the next ones.
                send(SessionUpdate.AgentMessageChunk(ContentBlock.Text((if (wroteBefore) "\n\n" else "") + text.trimStart())))
                wroteBefore = true
            } else {
                send(SessionUpdate.AgentMessageChunk(ContentBlock.Text(text)))
            }
        }

        override fun onToolCall(call: ToolCall) {
            val id = ToolCallId("tool-${counter.incrementAndGet()}")
            ids[call] = id
            currentTool = id
            send(SessionUpdate.ToolCall(id, ToolLabels.title(call), ToolLabels.kindOf(call.name), ToolCallStatus.IN_PROGRESS))
        }

        override fun onToolResult(call: ToolCall, result: ToolResult) {
            val id = ids.remove(call) ?: return
            send(
                SessionUpdate.ToolCallUpdate(
                    toolCallId = id,
                    status = if (result.success) ToolCallStatus.COMPLETED else ToolCallStatus.FAILED,
                    content = listOf(ToolCallContent.Content(ContentBlock.Text(result.content.take(MAX_RESULT_CHARS)))),
                ),
            )
            if (call.name == "todo_write" && result.success) send(plan())
        }

        override fun onNotice(message: String) {
            send(SessionUpdate.AgentThoughtChunk(ContentBlock.Text("· $message\n")))
        }

        override fun onChecks(report: EditChecks.Report) {
            send(
                SessionUpdate.ToolCall(
                    ToolCallId("check-${counter.incrementAndGet()}"),
                    "Checks: ${report.commands.joinToString(", ")}",
                    ToolKind.EXECUTE,
                    if (report.ok) ToolCallStatus.COMPLETED else ToolCallStatus.FAILED,
                    listOf(ToolCallContent.Content(ContentBlock.Text(report.summary.take(MAX_RESULT_CHARS)))),
                ),
            )
        }

        private fun plan() = SessionUpdate.PlanUpdate(
            state.todos.items.map {
                PlanEntry(
                    it.text, PlanEntryPriority.MEDIUM,
                    when (it.state) { TodoState.DONE -> PlanEntryStatus.COMPLETED; TodoState.IN_PROGRESS -> PlanEntryStatus.IN_PROGRESS; TodoState.PENDING -> PlanEntryStatus.PENDING },
                )
            },
        )
    }

    /**
     * Prompt blocks as the plain text the agent expects. Files the editor attached become `@{path}`
     * references (read through the editor, so unsaved text is used); other embedded text is inlined.
     */
    private fun promptText(content: List<ContentBlock>): String = content.mapNotNull { block ->
        when (block) {
            is ContentBlock.Text -> block.text
            is ContentBlock.ResourceLink -> fileReference(block.uri) ?: block.uri
            is ContentBlock.Resource -> when (val r = block.resource) {
                is EmbeddedResourceResource.TextResourceContents -> fileReference(r.uri) ?: "${r.uri}:\n${r.text}"
                is EmbeddedResourceResource.BlobResourceContents -> null
            }
            else -> null // images and audio are not advertised
        }
    }.joinToString("\n")

    private fun fileReference(uri: String): String? {
        val path = runCatching { Path.of(URI(uri)) }.getOrNull() ?: return null
        val root = cwd.toAbsolutePath().normalize()
        val normalized = path.toAbsolutePath().normalize()
        return if (normalized.startsWith(root)) "@{${root.relativize(normalized).joinToString("/")}}" else null
    }

    private companion object {
        const val MAX_RESULT_CHARS = 2_000
        val editCounter = AtomicInteger()
    }
}
