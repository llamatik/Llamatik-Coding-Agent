package com.llamatik.acp

import com.llamatik.agent.backends.InferenceParams
import com.llamatik.agent.core.session.ApprovalMode
import java.nio.file.Path

data class AcpOptions(
    val model: String? = null,
    val server: String? = null,
    val params: InferenceParams = InferenceParams(),
    /** Skip permission requests (the editor may have its own policy). */
    val autoApprove: Boolean = false,
    /** Apply edits without asking (commands are still asked about). */
    val acceptEdits: Boolean = false,
    /** Run the agent's commands in an OS sandbox instead of the editor's terminal. */
    val sandbox: Boolean = false,
    /** Commands run after each change; what they report goes back to the model. */
    val checks: List<String> = emptyList(),
    val checkTimeoutSeconds: Int = 120,
    /** A second model used for planning (plan mode). */
    val plannerModel: String? = null,
    val plannerServer: String? = null,
    /** Where conversations and your own commands and roles live. */
    val stateDir: Path = Path.of(System.getProperty("user.home"), ".llamatik"),
    val aggressive: Boolean = false,
    val help: Boolean = false,
    val version: Boolean = false,
)

/** The approval mode a new session starts in. */
fun AcpOptions.startMode(): ApprovalMode = if (autoApprove) ApprovalMode.AUTO else if (acceptEdits) ApprovalMode.EDITS else ApprovalMode.ASK

class UsageException(message: String) : Exception(message)

object AcpArgs {
    fun parse(args: List<String>): AcpOptions {
        var o = AcpOptions()
        var p = o.params
        var i = 0
        while (i < args.size) {
            val a = args[i]
            val (flag, inline) = if (a.startsWith("--") && '=' in a) a.substringBefore('=') to a.substringAfter('=') else a to null
            fun v(): String = inline ?: args.getOrNull(++i) ?: throw UsageException("Missing value for $flag")
            fun n(): Int = v().toIntOrNull() ?: throw UsageException("$flag needs a whole number")
            when (flag) {
                "-h", "--help" -> o = o.copy(help = true)
                "--version" -> o = o.copy(version = true)
                "-m", "--model" -> o = o.copy(model = v())
                "-s", "--server" -> o = o.copy(server = v())
                "--auto-approve" -> o = o.copy(autoApprove = true)
                "--accept-edits" -> o = o.copy(acceptEdits = true)
                "--sandbox" -> o = o.copy(sandbox = true)
                "--check" -> o = o.copy(checks = o.checks + v())
                "--planner-model" -> o = o.copy(plannerModel = v())
                "--planner-server" -> o = o.copy(plannerServer = v())
                "--aggressive" -> o = o.copy(aggressive = true)
                "--temperature" -> p = p.copy(temperature = v().toDoubleOrNull() ?: throw UsageException("--temperature needs a number"))
                "--max-tokens" -> p = p.copy(maxTokens = n())
                "--context" -> p = p.copy(contextSize = n())
                "--threads" -> p = p.copy(threads = n())
                "--gpu-layers" -> p = p.copy(gpuLayers = n())
                else -> throw UsageException(if (a.startsWith("-")) "Unknown option: $a" else "Unexpected argument: $a")
            }
            i++
        }
        if (o.plannerModel != null && o.plannerServer != null) throw UsageException("Use either --planner-model or --planner-server, not both")
        return o.copy(params = p)
    }

    val USAGE = """
        |Usage: llamatik-acp [options]
        |
        |Llamatik as an Agent Client Protocol agent. An ACP editor launches this command and talks to it over
        |stdin/stdout; the editor chooses the project folder for each session.
        |
        |Model (one of):
        |  -m, --model <file.gguf>     run a local GGUF model in-process
        |  -s, --server <host[:port]>  use a Llamatik server
        |
        |Options:
        |      --auto-approve          do not ask the editor before edits and commands
        |      --accept-edits          apply edits without asking (commands are still asked about)
        |      --sandbox               run commands in an OS sandbox (no network, writes only in the project) instead of the editor's terminal
        |      --check <command>       run this after every change and show the agent what it reports (repeatable)
        |      --planner-model <file>  use another local model for plan mode; or --planner-server <host[:port]>
        |      --aggressive            use the aggressive execution mode
        |      --temperature <n>  --max-tokens <n>  --context <n>  --threads <n>  --gpu-layers <n>
        |  -h, --help                  show this help
        |      --version               show the version
        |
        |In the editor: the agent offers modes (ask, edits, plan, auto) and slash commands (/context, /compact, /undo,
        |/commit, ...; type / to see them). Conversations are saved and can be loaded again.
        |
        |Editor configuration (example, Zed):
        |  "agent_servers": { "Llamatik": { "command": "llamatik-acp", "args": ["--server", "mac-studio.local"] } }
    """.trimMargin()
}
