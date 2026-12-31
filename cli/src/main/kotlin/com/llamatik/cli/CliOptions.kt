package com.llamatik.cli

import com.llamatik.agent.backends.InferenceParams
import com.llamatik.agent.backends.auto.AutoTuner
import com.llamatik.agent.backends.auto.Suggestion
import com.llamatik.agent.core.agent.CodingLimits
import com.llamatik.agent.core.backend.LoraAdapter
import java.io.File
import java.nio.file.Path

/** Everything the command line can ask for. */
data class CliOptions(
    val model: String? = null,
    val server: String? = null,
    /** Look for Llamatik servers on the local network and pick one (instead of `--server`). */
    val discover: Boolean = false,
    /** One-shot prompt (`-p`); null starts the interactive session. */
    val prompt: String? = null,
    val workDir: Path = Path.of("").toAbsolutePath(),
    /** Approve every edit and command without asking. */
    val yes: Boolean = false,
    val aggressive: Boolean = false,
    /** Print every model reply as it arrives (for diagnosing odd behaviour). */
    val debug: Boolean = false,
    /** Keep the native library's own log output (hidden by the launcher unless this is set). */
    val nativeLogs: Boolean = false,
    val params: InferenceParams = InferenceParams(),
    /** Inference values given as flags, so they win over the settings files. */
    val flagOverrides: InferenceOverrides = InferenceOverrides(),
    /** Agent-loop values given as flags. */
    val agentFlags: AgentOverrides = AgentOverrides(),
    /** How the agent loop behaves (steps, budgets, ...); set from the settings files and flags. */
    val limits: CodingLimits = CodingLimits(),
    /** An extra settings file (`--config`) read after the standard ones. */
    val configFile: Path? = null,
    /** Settings files that were read, and warnings about them, for `/config`. */
    val configFiles: List<String> = emptyList(),
    val configWarnings: List<String> = emptyList(),
    /** Directory names the file tools skip: git submodules (vendored code) plus the `ignore` setting. */
    val ignoredDirs: Set<String> = emptySet(),
    /** `--no-auto`: do not tune the settings to this machine. */
    val noAuto: Boolean = false,
    /** What the machine tuning chose, and why (empty when it did not run). */
    val autoNotes: List<String> = emptyList(),
    /** Apply edits without asking (commands are still asked about). */
    val acceptEdits: Boolean = false,
    /** Run the agent's commands in an OS sandbox. */
    val sandbox: Boolean = false,
    /** Commands run after each change (`--check`, or `hooks.afterEdit`), and how long each may take. */
    val checks: List<String> = emptyList(),
    val checkTimeoutSeconds: Int = 120,
    /** A second model used for planning (`/plan`): a model file or a server, like the main one. */
    val plannerModel: String? = null,
    val plannerServer: String? = null,
    /** `--output-format json`: print one JSON document instead of the live display (needs `-p`). */
    val outputJson: Boolean = false,
    /** `--stdin`: wait for piped input even when it is slow to arrive (it is also read, briefly, without the flag). */
    val forceStdin: Boolean = false,
    /** Text piped in on stdin, given to the agent with the prompt. */
    val stdin: String? = null,
    /** `--continue`: pick up the latest conversation of this project. */
    val resume: Boolean = false,
    /** `--lora path[:scale]`, repeatable. */
    val lora: List<LoraAdapter> = emptyList(),
    val help: Boolean = false,
    val version: Boolean = false,
)

class UsageException(message: String) : Exception(message)

/** The options with the settings files folded in: defaults < files < flags. */
fun CliOptions.withSettings(
    loaded: LoadedSettings,
    tune: (File, AutoSettings) -> Suggestion? = ::tuneForThisMachine,
): CliOptions {
    val s = loaded.settings
    // A model or server given as a flag replaces the one in the files (they cannot be combined).
    val flagPicksBackend = model != null || server != null || discover
    val model = if (flagPicksBackend) model else s.model
    val server = if (flagPicksBackend) server else s.server
    if (model != null && server != null) throw SettingsException("Settings name both a model and a server; keep one.")
    val plannerBoth = if (plannerModel != null || plannerServer != null) plannerModel != null && plannerServer != null else s.planner.model != null && s.planner.server != null
    if (plannerBoth) throw SettingsException("The planner names both a model and a server; keep one.")
    // Only a local model runs on this machine; a server decides for itself.
    val tuned = if (model != null && !noAuto && s.auto.enabled != false) tune(File(model), s.auto) else null
    val fromMachine = tuned?.let {
        InferenceOverrides(contextSize = it.contextSize, threads = it.threads, gpuLayers = it.gpuLayers, batchSize = it.batchSize, maxTokens = it.maxTokens, flashAttention = it.flashAttention)
    } ?: InferenceOverrides()
    return copy(
        model = model, server = server,
        yes = yes || s.autoApprove == true,
        acceptEdits = acceptEdits || s.acceptEdits == true,
        sandbox = sandbox || s.sandbox == true,
        checks = checks.ifEmpty { s.hooks.afterEdit },
        checkTimeoutSeconds = s.hooks.timeoutSeconds ?: checkTimeoutSeconds,
        plannerModel = if (plannerModel != null || plannerServer != null) plannerModel else s.planner.model,
        plannerServer = if (plannerModel != null || plannerServer != null) plannerServer else s.planner.server,
        // defaults < tuned for this machine < settings files < flags
        params = fromMachine.over(s.inference).over(flagOverrides).applyTo(InferenceParams()).copy(loraAdapters = lora),
        autoNotes = tuned?.notes.orEmpty(),
        limits = s.agent.over(agentFlags).applyTo(CodingLimits()),
        configFiles = loaded.files, configWarnings = loaded.warnings,
        ignoredDirs = submoduleDirs(workDir) + s.ignore,
    )
}

object CliArgs {
    fun parse(args: List<String>): CliOptions {
        var o = CliOptions()
        var p = o.params
        var f = o.flagOverrides
        var af = o.agentFlags
        var i = 0
        fun value(flag: String): String {
            if (i + 1 >= args.size) throw UsageException("Missing value for $flag")
            return args[++i]
        }
        fun int(flag: String): Int = value(flag).toIntOrNull() ?: throw UsageException("$flag needs a whole number")
        while (i < args.size) {
            val a = args[i]
            // --flag=value form
            val (flag, inline) = if (a.startsWith("--") && '=' in a) a.substringBefore('=') to a.substringAfter('=') else a to null
            fun v(): String = inline ?: value(flag)
            fun n(): Int = inline?.toIntOrNull() ?: if (inline != null) throw UsageException("$flag needs a whole number") else int(flag)
            when (flag) {
                "-h", "--help" -> o = o.copy(help = true)
                "--version" -> o = o.copy(version = true)
                "-m", "--model" -> o = o.copy(model = v())
                "-s", "--server" -> o = o.copy(server = v())
                "--discover" -> o = o.copy(discover = true)
                "-p", "--prompt" -> o = o.copy(prompt = v())
                "-c", "--continue" -> o = o.copy(resume = true)
                "-C", "--cwd" -> o = o.copy(workDir = Path.of(v()).toAbsolutePath().normalize())
                "-y", "--yes" -> o = o.copy(yes = true)
                "--accept-edits" -> o = o.copy(acceptEdits = true)
                "--sandbox" -> o = o.copy(sandbox = true)
                "--check" -> o = o.copy(checks = o.checks + v())
                "--planner-model" -> o = o.copy(plannerModel = v())
                "--planner-server" -> o = o.copy(plannerServer = v())
                "--stdin" -> o = o.copy(forceStdin = true)
                "--output-format" -> o = o.copy(outputJson = when (val f = v()) {
                    "json" -> true
                    "text" -> false
                    else -> throw UsageException("--output-format must be text or json (got $f)")
                })
                "--aggressive" -> o = o.copy(aggressive = true)
                "--debug" -> o = o.copy(debug = true)
                "--native-logs" -> o = o.copy(nativeLogs = true)
                "--config" -> o = o.copy(configFile = Path.of(v()).toAbsolutePath().normalize())
                "--temperature" -> { val x = v().toDoubleOrNull() ?: throw UsageException("--temperature needs a number"); p = p.copy(temperature = x); f = f.copy(temperature = x) }
                "--max-tokens" -> { val x = n(); p = p.copy(maxTokens = x); f = f.copy(maxTokens = x) }
                "--context" -> { val x = n(); p = p.copy(contextSize = x); f = f.copy(contextSize = x) }
                "--threads" -> { val x = n(); p = p.copy(threads = x); f = f.copy(threads = x) }
                "--gpu-layers" -> { val x = n(); p = p.copy(gpuLayers = x); f = f.copy(gpuLayers = x) }
                "--batch-size" -> { val x = n(); p = p.copy(batchSize = x); f = f.copy(batchSize = x) }
                "--top-p" -> { val x = v().toDoubleOrNull() ?: throw UsageException("--top-p needs a number"); p = p.copy(topP = x); f = f.copy(topP = x) }
                "--top-k" -> { val x = n(); p = p.copy(topK = x); f = f.copy(topK = x) }
                "--repeat-penalty" -> { val x = v().toDoubleOrNull() ?: throw UsageException("--repeat-penalty needs a number"); p = p.copy(repeatPenalty = x); f = f.copy(repeatPenalty = x) }
                "--flash-attention" -> { p = p.copy(flashAttention = true); f = f.copy(flashAttention = true) }
                "--no-mmap" -> { p = p.copy(useMmap = false); f = f.copy(useMmap = false) }
                "--lora" -> {
                    val spec = v()
                    val at = spec.lastIndexOf(':')
                    val scale = if (at > 1) spec.substring(at + 1).toFloatOrNull() else null
                    val adapter = if (scale != null) LoraAdapter(spec.substring(0, at), scale) else LoraAdapter(spec)
                    o = o.copy(lora = o.lora + adapter)
                }
                "--no-auto" -> o = o.copy(noAuto = true)
                "--max-steps" -> { val x = n(); af = af.copy(maxSteps = x) }
                "--think" -> af = af.copy(thinking = true)
                else -> throw UsageException(
                    if (a.startsWith("-")) "Unknown option: $a"
                    else "Unexpected argument: $a (put the prompt after -p)",
                )
            }
            i++
        }
        if (o.discover && (o.server != null || o.model != null)) {
            throw UsageException("--discover looks for a server by itself; do not combine it with --server or --model")
        }
        if (o.outputJson && o.prompt == null) throw UsageException("--output-format json needs a prompt (-p)")
        if (o.plannerModel != null && o.plannerServer != null) throw UsageException("Use either --planner-model or --planner-server, not both")
        return o.copy(params = p, flagOverrides = f, agentFlags = af)
    }

    val HELP = """
        |Commands:
        |  /mode [name]    approval mode: ask, edits (apply edits, ask about commands), plan, auto; no name cycles
        |  /context        how full the context window is
        |  /compact [what] summarize the conversation to free context (optionally say what to keep)
        |  /resume [n]     list earlier conversations of this project, or continue number n
        |  /undo, /redo    take back the edits of the last task / put them back
        |  /rewind [what]  forget the last task: chat, code or both (default)
        |  /agent [name]   act in a role from .llamatik/agents (/agent off to leave it)
        |  /stats          tokens per second and time spent this session
        |  /plan           toggle plan mode: the agent may look but not change anything
        |  /init           have the agent write LLAMATIK.md (project notes for it)
        |  /diff, /status  show uncommitted changes / the git status
        |  /commit         write a commit message for the changes and commit them
        |  /permissions    commands always allowed in this project
        |  /memory         show the notes saved with #
        |  /config         show the settings in effect
        |  /clear          forget the conversation
        |  /yes            toggle auto-approve
        |  /exit           leave
        |
        |While the agent works: Esc (or Ctrl-C) stops it; type and press Enter to tell it something.
        |Also: @path attaches a file (Tab completes), !cmd runs a command and tells the agent, #note remembers a note about the project.
    """.trimMargin()

    val USAGE = """
        |Usage: llamatik [options]
        |
        |Runs the Llamatik coding agent in your terminal, on a local model or a Llamatik server.
        |
        |Model (one of):
        |  -m, --model <file.gguf>     run a local GGUF model in-process
        |  -s, --server <host[:port]>  use a Llamatik server (e.g. the Llamatik app with "Share this device")
        |      --discover              scan the local network for Llamatik servers and choose one
        |
        |Session:
        |  -p, --prompt <text>         run one task and exit (otherwise an interactive session starts)
        |  -c, --continue              continue the latest conversation of this project
        |  -C, --cwd <dir>             project directory (default: current directory)
        |  -y, --yes                   apply edits and run commands without asking
        |      --accept-edits          apply edits without asking (commands are still asked about)
        |      --sandbox               run the agent's commands where they cannot use the network or write outside the project
        |      --check <command>       run this after every change and show the agent what it reports (repeatable)
        |      --planner-model <file>  use another local model for planning (/plan); or --planner-server <host[:port]>
        |      --output-format <fmt>   with -p: text (default) or json (one JSON document with the answer, tool calls and timings)
        |      --stdin                 wait for text piped on stdin and give it to the agent with the prompt
        |      --aggressive            use the aggressive execution mode
        |      --debug                 print each raw model reply
        |      --native-logs           show llama.cpp's own log output (hidden by default)
        |
        |Inference (the same options as the Llamatik app):
        |      --temperature <n>       sampling temperature (default 0.7)
        |      --max-tokens <n>        tokens per reply (default 8192)
        |      --context <n>           context size in tokens (default 16384)
        |      --batch-size <n>        prompt batch size (default 2048)
        |      --top-p <n>             nucleus sampling (default 0.95)
        |      --top-k <n>             top-k sampling (default 40)
        |      --repeat-penalty <n>    repetition penalty (default 1.1)
        |      --threads <n>           CPU threads
        |      --gpu-layers <n>        layers offloaded to the GPU (0 = CPU only, -1 = all, -2 = platform default)
        |      --lora <file[:scale]>   apply a LoRA adapter (GGUF) to the local model; repeatable
        |      --flash-attention       enable flash attention
        |      --no-mmap               do not memory-map the model file
        |
        |Agent:
        |      --max-steps <n>         model calls allowed per task (default 30)
        |      --think                 let reasoning models think before each reply (slower)
        |
        |Machine tuning:
        |  Unless you set them, the context size, threads, batch size and GPU layers are chosen from this
        |  machine's memory and cores and the model's own size. Use --no-auto (or "auto": false) to turn it off.
        |      --no-auto               use fixed defaults instead
        |
        |Settings files (JSON, flags win over them; see /config in a session):
        |  ~/.llamatik/settings.json                 your defaults for every project
        |  <project>/.llamatik/settings.json         shared with the project
        |  <project>/.llamatik/settings.local.json   yours, for this project only
        |      --config <file>         read one more settings file on top of those
        |
        |  -h, --help                  show this help
        |      --version               show the version
        |
        |In a session: type /help for the commands, @path to attach a file, !cmd to run a command, #note to remember something.
    """.trimMargin()
}

/** The default tuner: reads the machine and the model file; null when the model cannot be read (the backend reports that). */
fun tuneForThisMachine(model: File, auto: AutoSettings): Suggestion? {
    if (!model.isFile) return null
    return try {
        AutoTuner.tune(
            model,
            maxContext = auto.maxContext ?: AutoTuner.DEFAULT_MAX_CONTEXT,
            memoryBudgetBytes = auto.memoryBudgetMb?.let { it.toLong() * (1L shl 20) },
        )
    } catch (_: Exception) {
        null
    }
}

/** Directory names of the git submodules of [project] (`path = ...` lines of `.gitmodules`): vendored code, not the project's own. */
fun submoduleDirs(project: Path): Set<String> {
    val file = project.resolve(".gitmodules").toFile()
    if (!file.isFile) return emptySet()
    return runCatching {
        file.readLines().mapNotNull { Regex("""^\s*path\s*=\s*(.+?)\s*$""").find(it)?.groupValues?.get(1) }
            .map { it.trim('/').substringAfterLast('/') }.filter { it.isNotEmpty() }.toSet()
    }.getOrDefault(emptySet())
}
