package com.llamatik.cli

import com.google.gson.JsonParser
import com.llamatik.agent.backends.BackendHandle
import com.llamatik.agent.backends.InferenceParams
import com.llamatik.agent.core.backend.AssistantBackend
import com.llamatik.agent.core.session.SessionStats
import com.llamatik.agent.core.testing.FakeBackend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.PipedInputStream
import java.nio.file.Path

class WorkflowCommandsTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun call(name: String, vararg args: Pair<String, String>) =
        "<tool_call name=\"$name\">" + args.joinToString("") { "<arg name=\"${it.first}\">${it.second}</arg>" } + "</tool_call>"

    private fun handle(backend: AssistantBackend, description: String = "fake backend") =
        BackendHandle(backend, InferenceParams(contextSize = 4096, maxTokens = 512, threads = 1).toConfig("fake"), description)

    private val state by lazy { tmp.newFolder("state").toPath() }

    private fun app(options: CliOptions, terminal: Terminal, backend: AssistantBackend, planner: AssistantBackend? = null) =
        CliApp(options, terminal, state, planner?.let { p -> { handle(p, "planner model") } }) { handle(backend) }

    private fun project(vararg files: Pair<String, String>): File {
        val root = tmp.newFolder("project")
        files.forEach { (path, text) -> File(root, path).apply { parentFile.mkdirs(); writeText(text) } }
        return root
    }

    // ── Settings and flags ───────────────────────────────────────────────────

    @Test
    fun `the new settings are read from a settings file`() {
        val (s, warnings) = SettingsLoader.parse("""
            { "sandbox": true,
              "permissions": { "acceptEdits": true },
              "hooks": { "afterEdit": ["./gradlew compileKotlin", "ktlint ${'$'}FILES"], "timeoutSeconds": 300 },
              "planner": { "server": "big-box:8080" },
              "agent": { "repoMapChars": 5000, "instructionChars": 7000, "autoCompactAt": 0.5 } }
        """.trimIndent(), "f.json")
        assertTrue(warnings.isEmpty())
        assertEquals(true, s.sandbox); assertEquals(true, s.acceptEdits)
        assertEquals(listOf("./gradlew compileKotlin", "ktlint \$FILES"), s.hooks.afterEdit)
        assertEquals(300, s.hooks.timeoutSeconds)
        assertEquals("big-box:8080", s.planner.server)
        assertEquals(5000, s.agent.repoMapChars); assertEquals(7000, s.agent.instructionChars); assertEquals(0.5, s.agent.autoCompactAt!!, 0.0)
    }

    @Test
    fun `typos inside the new sections are reported`() {
        val (_, warnings) = SettingsLoader.parse("""{ "hooks": { "afterEdits": ["x"] }, "planner": { "modle": "m" } }""", "f.json")
        assertTrue(warnings.any { it.contains("hooks.afterEdits") })
        assertTrue(warnings.any { it.contains("planner.modle") })
    }

    @Test
    fun `settings fold into the options and flags win`() {
        val loaded = LoadedSettings(SettingsLoader.parse("""{ "hooks": { "afterEdit": ["a"] }, "sandbox": true, "planner": { "model": "p.gguf" } }""", "f").first, emptyList(), emptyList())
        val plain = CliOptions().withSettings(loaded) { _, _ -> null }
        assertEquals(listOf("a"), plain.checks); assertTrue(plain.sandbox); assertEquals("p.gguf", plain.plannerModel)
        val flags = CliArgs.parse(listOf("--check", "b", "--check", "c", "--planner-server", "box")).withSettings(loaded) { _, _ -> null }
        assertEquals(listOf("b", "c"), flags.checks)
        assertEquals("box", flags.plannerServer); assertNull(flags.plannerModel)
    }

    @Test
    fun `the new flags are parsed and bad combinations are refused`() {
        val o = CliArgs.parse(listOf("-p", "x", "--accept-edits", "--sandbox", "--output-format", "json", "--stdin", "--planner-model", "p.gguf", "-c"))
        assertTrue(o.acceptEdits && o.sandbox && o.outputJson && o.forceStdin && o.resume)
        assertEquals("p.gguf", o.plannerModel)
        for (bad in listOf(listOf("--output-format", "json"), listOf("--output-format", "xml", "-p", "x"), listOf("--planner-model", "a", "--planner-server", "b"))) {
            try { CliArgs.parse(bad); fail("expected a usage error for $bad") } catch (_: UsageException) {}
        }
    }

    // ── Modes ────────────────────────────────────────────────────────────────

    @Test
    fun `accept-edits mode applies edits without asking but still asks about commands`() {
        val root = project("A.kt" to "old\n")
        val backend = FakeBackend(call("write_file", "path" to "A.kt", "content" to "new\n"), call("terminal_run", "command" to "./gradlew test"), "Done.")
        val t = ScriptedTerminal("n")
        app(CliOptions(prompt = "go", workDir = root.toPath(), acceptEdits = true), t, backend).run()
        assertEquals("new\n", File(root, "A.kt").readText())
        assertTrue(t.out.contains("+new"))
        assertEquals("only the command was asked about", 1, t.prompts.size)
        assertTrue(t.prompts.single().contains("Run `./gradlew test`"))
    }

    @Test
    fun `mode cycles and names the prompt`() {
        val root = project("A.kt" to "x")
        val t = ScriptedTerminal("/mode", "/mode", "/mode", "/mode", "/mode auto", "/mode bogus", "/exit")
        app(CliOptions(workDir = root.toPath()), t, FakeBackend()).run()
        assertTrue(t.out.contains("Mode: edits."))
        assertTrue(t.out.contains("Mode: plan."))
        assertTrue(t.out.contains("Mode: auto."))
        assertTrue(t.out.contains("Mode: ask."))
        assertTrue(t.out.contains("Modes: ask, edits, plan, auto"))
        assertEquals("\n> ", t.prompts[0]); assertEquals("\n[edits] > ", t.prompts[1]); assertEquals("\n[plan] > ", t.prompts[2])
        assertEquals("\n[auto] > ", t.prompts[3]); assertEquals("\n> ", t.prompts[4])
    }

    @Test
    fun `leaving plan mode returns to the mode before it`() {
        val root = project("A.kt" to "x")
        val t = ScriptedTerminal("/mode edits", "/plan", "/plan", "/exit")
        app(CliOptions(workDir = root.toPath()), t, FakeBackend()).run()
        assertEquals("\n[edits] > ", t.prompts[3])
    }

    // ── Checks, JSON, stdin ──────────────────────────────────────────────────

    @Test
    fun `checks run after an edit and are shown and given to the model`() {
        val root = project("A.kt" to "old\n")
        val backend = FakeBackend(call("write_file", "path" to "A.kt", "content" to "new\n"), "Done.")
        val t = ScriptedTerminal()
        app(CliOptions(prompt = "go", workDir = root.toPath(), yes = true, checks = listOf("false")), t, backend).run()
        assertTrue(t.out.contains("checks failed"))
        assertTrue(backend.capturedRequests[1].messages.last().content.contains("<checks>"))
        val ok = ScriptedTerminal()
        app(CliOptions(prompt = "go", workDir = root.toPath(), yes = true, checks = listOf("true")), ok, FakeBackend(call("write_file", "path" to "A.kt", "content" to "newer\n"), "Done.")).run()
        assertTrue(ok.out.contains("checks passed"))
    }

    @Test
    fun `json output is one document on stdout and everything else goes to stderr`() {
        val root = project("A.kt" to "fun a() {}\n")
        val backend = FakeBackend(call("read_file", "path" to "A.kt"), "A.kt has one function.")
        val t = ScriptedTerminal()
        val code = app(CliOptions(prompt = "what is in A.kt?", workDir = root.toPath(), outputJson = true), t, backend).run()
        assertEquals(0, code)
        val json = JsonParser.parseString(t.out.toString()).asJsonObject
        assertTrue(json["success"].asBoolean)
        assertEquals("A.kt has one function.", json["result"].asString)
        assertEquals("read_file", json["toolCalls"].asJsonArray[0].asJsonObject["tool"].asString)
        assertEquals(2, json["usage"].asJsonObject["requests"].asInt)
        assertEquals("nothing but the JSON is printed", "", t.err.toString())
    }

    @Test
    fun `json output reports a failure`() {
        val failing = object : AssistantBackend {
            override fun isModelLoaded() = true
            override fun selectedModelLabel() = "x"
            override fun generate(request: com.llamatik.agent.core.backend.GenerationRequest, callbacks: com.llamatik.agent.core.backend.GenerationCallbacks): com.llamatik.agent.core.backend.GenerationHandle {
                callbacks.onError("model exploded", null)
                return object : com.llamatik.agent.core.backend.GenerationHandle { override fun cancel() {}; override val isCancelled = false }
            }
        }
        val t = ScriptedTerminal()
        assertEquals(1, app(CliOptions(prompt = "x", workDir = project().toPath(), outputJson = true), t, failing).run())
        val json = JsonParser.parseString(t.out.toString()).asJsonObject
        assertFalse(json["success"].asBoolean)
        assertEquals("model exploded", json["error"].asString)
    }

    @Test
    fun `piped text goes to the agent with the prompt`() {
        val root = project("A.kt" to "x")
        val backend = FakeBackend("Looks fine.")
        app(CliOptions(prompt = "review this diff", stdin = "- old line\n+ new line", workDir = root.toPath()), ScriptedTerminal(), backend).run()
        val sent = backend.capturedRequests[0].messages.last().content
        assertTrue(sent.contains("review this diff") && sent.contains("<stdin>\n- old line\n+ new line\n</stdin>"))
    }

    @Test
    fun `piped input is read to its end, ignored at a terminal, and given up on when nothing arrives`() {
        assertEquals("hello\n", PipedInput.read("hello\n".byteInputStream(), console = false, force = false))
        assertNull(PipedInput.read("".byteInputStream(), console = false, force = false))
        assertNull(PipedInput.read("typed".byteInputStream(), console = true, force = false))
        assertEquals("forced", PipedInput.read("forced".byteInputStream(), console = true, force = true))
        val silent = PipedInputStream().also { java.io.PipedOutputStream(it) } // open, never written
        val started = System.nanoTime()
        assertNull(PipedInput.read(silent, console = false, force = false, waitMs = 150))
        assertTrue("it must not wait forever", (System.nanoTime() - started) / 1_000_000 < 3_000)
        assertTrue(PipedInput.read("x".repeat(50).byteInputStream(), console = false, force = false, maxChars = 10)!!.contains("[… cut]"))
    }

    // ── Conversation commands ────────────────────────────────────────────────

    @Test
    fun `stats report what the session did`() {
        val root = project("A.kt" to "x")
        val t = ScriptedTerminal("/stats", "hello", "/stats", "/exit")
        app(CliOptions(workDir = root.toPath()), t, FakeBackend("Hi there.")).run()
        assertTrue(t.out.contains("No requests yet."))
        assertTrue(t.out.contains("Tasks: 1 · requests to the model: 1"))
    }

    @Test
    fun `rewind forgets the last task, its edits, or both`() {
        val root = project("A.kt" to "old\n")
        val backend = FakeBackend("First answer.", call("write_file", "path" to "A.kt", "content" to "new\n"), "Changed it.", "Third answer.")
        val t = ScriptedTerminal("first question", "change it", "/rewind chat", "after", "/exit")
        app(CliOptions(workDir = root.toPath(), yes = true), t, backend).run()
        val last = backend.capturedRequests.last().messages.map { it.content }
        assertTrue(last.any { it == "first question" })
        assertFalse("the rewound task is gone", last.any { it == "change it" })
        assertEquals("chat only: the edit stays", "new\n", File(root, "A.kt").readText())

        val root2 = project2("A.kt" to "old\n")
        val b2 = FakeBackend(call("write_file", "path" to "A.kt", "content" to "new\n"), "Changed it.")
        val t2 = ScriptedTerminal("change it", "/rewind", "/rewind", "/exit")
        app(CliOptions(workDir = root2.toPath(), yes = true), t2, b2).run()
        assertEquals("both: the edit is undone", "old\n", File(root2, "A.kt").readText())
        assertTrue(t2.out.contains("Forgot the last task"))
        assertTrue(t2.out.contains("Nothing to rewind."))
    }

    private fun project2(vararg files: Pair<String, String>): File {
        val root = tmp.newFolder("project2")
        files.forEach { (path, text) -> File(root, path).apply { parentFile.mkdirs(); writeText(text) } }
        return root
    }

    @Test
    fun `redo applies again what undo took back`() {
        val root = project("A.kt" to "old\n")
        val backend = FakeBackend(call("write_file", "path" to "A.kt", "content" to "new\n"), "Done.")
        val t = ScriptedTerminal("change", "/undo", "/redo", "/redo", "/exit")
        app(CliOptions(workDir = root.toPath(), yes = true), t, backend).run()
        assertEquals("new\n", File(root, "A.kt").readText())
        assertTrue(t.out.contains("re-applied A.kt"))
        assertTrue(t.out.contains("Nothing to redo."))
    }

    // ── Roles and the planner ────────────────────────────────────────────────

    @Test
    fun `a role adds instructions and limits the tools`() {
        val root = project(
            "A.kt" to "x",
            ".llamatik/agents/reviewer.md" to "---\ndescription: Finds bugs\ntools: read_file\n---\nYou only review code.",
        )
        val backend = FakeBackend(call("write_file", "path" to "A.kt", "content" to "y"), "Cannot edit as a reviewer.")
        val t = ScriptedTerminal("/agent", "/agent reviewer", "fix A.kt", "/agent off", "/agent nope", "/exit")
        app(CliOptions(workDir = root.toPath()), t, backend).run()
        assertTrue(t.out.contains("reviewer") && t.out.contains("Finds bugs"))
        assertTrue(t.prompts.any { it == "\n[reviewer] > " })
        assertTrue(backend.capturedRequests[0].systemPrompt.contains("# Role: reviewer"))
        assertEquals("x", File(root, "A.kt").readText())
        assertTrue(backend.capturedRequests[1].messages.last().content.contains("not available in this role"))
        assertTrue(t.out.contains("Back to the default role."))
        assertTrue(t.out.contains("No role named nope"))
    }

    @Test
    fun `the planner model plans and the main model works`() {
        val root = project("A.kt" to "x")
        val main = FakeBackend("main answer")
        val planner = FakeBackend("1. change A.kt")
        val t = ScriptedTerminal("/plan", "how would you change A.kt?", "/plan", "now do it", "/exit")
        app(CliOptions(workDir = root.toPath(), plannerServer = "planner-box"), t, main, planner).run()
        assertEquals(1, planner.capturedRequests.size)
        assertEquals(1, main.capturedRequests.size)
        assertTrue(t.out.contains("planning with planner model"))
        assertTrue(t.out.contains("the planner model is in charge"))
    }

    @Test
    fun `the planner is not started when it is never used`() {
        var started = false
        val root = project("A.kt" to "x")
        val app = CliApp(CliOptions(workDir = root.toPath(), plannerServer = "p"), ScriptedTerminal("hi", "/exit"), state, { started = true; handle(FakeBackend()) }) { handle(FakeBackend("ok")) }
        app.run()
        assertFalse(started)
    }

    // ── Steering, completion ─────────────────────────────────────────────────

    @Test
    fun `a message typed while the agent works reaches it`() {
        val root = project("A.kt" to "x")
        val backend = FakeBackend(call("read_file", "path" to "A.kt"), "Done.")
        val t = object : ScriptedTerminal("go on", "/exit") {
            override fun steering(onMessage: (String) -> Unit, onCancel: () -> Unit): AutoCloseable { onMessage("and keep it short"); return AutoCloseable {} }
        }
        app(CliOptions(workDir = root.toPath()), t, backend).run()
        assertTrue(backend.capturedRequests[0].messages.any { it.content.contains("and keep it short") })
        assertTrue(t.out.contains("You: and keep it short"))
    }

    @Test
    fun `the new commands appear in help and completion`() {
        val root = project("A.kt" to "x")
        val t = ScriptedTerminal("/help", "/exit")
        var completions: ((String, Boolean) -> List<String>)? = null
        val capturing = object : ScriptedTerminal("/help", "/exit") {
            override fun setCompletions(completions: (word: String, first: Boolean) -> List<String>) { this@WorkflowCommandsTest.captured = completions }
        }
        app(CliOptions(workDir = root.toPath()), capturing, FakeBackend()).run()
        completions = captured
        assertTrue(completions!!("/re", true).containsAll(listOf("/redo", "/resume", "/rewind")))
        assertTrue(completions("/mo", true).contains("/mode"))
        assertTrue(capturing.out.contains("/mode") && capturing.out.contains("/rewind") && capturing.out.contains("/stats") && capturing.out.contains("/agent"))
        assertTrue(t.out.isEmpty())
    }

    private var captured: ((String, Boolean) -> List<String>)? = null

    @Test
    fun `session stats add up requests tokens and time`() {
        val stats = SessionStats()
        assertEquals("No requests yet.", stats.render())
        stats.requestStarted(); stats.prompt(1200); stats.token(1); Thread.sleep(20); stats.token(40); stats.requestEnded(); stats.taskEnded(50_000_000)
        assertEquals(1, stats.requests); assertEquals(40L, stats.generatedTokens); assertEquals(1200L, stats.promptTokens)
        assertTrue(stats.tokensPerSecond > 0)
        assertTrue(stats.render().contains("Generated: 40 tokens"))
    }

    @Test
    fun `pressing escape while it works stops the task`() {
        val root = project("A.kt" to "x")
        val backend = FakeBackend(call("read_file", "path" to "A.kt"), "Never reached.")
        val t = object : ScriptedTerminal("go on", "/exit") {
            override fun steering(onMessage: (String) -> Unit, onCancel: () -> Unit): AutoCloseable { onCancel(); return AutoCloseable {} }
        }
        app(CliOptions(workDir = root.toPath()), t, backend).run()
        assertTrue(t.out.contains("Cancelled."))
        assertFalse(t.out.contains("Never reached."))
    }

    // ── The keys behind it ───────────────────────────────────────────────────

    private class Keys {
        val messages = mutableListOf<String>(); var cancels = 0; var typed = ""
        val input = SteeringInput({ messages += it }, { cancels++ }, { typed = it })
        /** Feeds [keys]; the bytes after an Esc are the next ones of the sequence, and when none are left nothing arrives. */
        fun press(vararg keys: Int) {
            val queue = ArrayDeque(keys.toList())
            while (queue.isNotEmpty()) input.key(queue.removeFirst()) { _ -> queue.removeFirstOrNull() ?: -2 }
        }
    }

    @Test
    fun `a lone escape cancels but arrow keys and alt keys do not`() {
        val k = Keys()
        k.press(27)
        assertEquals(1, k.cancels)
        k.press(27, '['.code, 'A'.code)            // up arrow
        k.press(27, 'O'.code, 'H'.code)            // home
        k.press(27, '['.code, '1'.code, ';'.code, '5'.code, 'C'.code) // ctrl+right
        k.press(27, 'b'.code)                      // alt+b
        assertEquals("none of those cancel", 1, k.cancels)
        assertEquals("and none of them typed anything", "", k.typed)
        k.press(27, 27)
        assertEquals("Esc Esc cancels", 2, k.cancels)
    }

    @Test
    fun `escape clears a half-typed message before it cancels`() {
        val k = Keys()
        k.press('h'.code, 'i'.code)
        assertEquals("hi", k.typed)
        k.press(27)
        assertEquals("", k.typed); assertEquals(0, k.cancels)
        k.press(27)
        assertEquals(1, k.cancels)
    }

    @Test
    fun `typing sends on enter and backspace edits`() {
        val k = Keys()
        k.press('a'.code, 'b'.code, 'c'.code, 127, 'd'.code, 13)
        assertEquals(listOf("abd"), k.messages)
        k.press(13, ' '.code, 13)
        assertEquals("empty lines send nothing", 1, k.messages.size)
        assertEquals("", k.typed)
    }
}
