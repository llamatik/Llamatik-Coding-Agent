package com.llamatik.cli

import com.llamatik.agent.backends.BackendHandle
import com.llamatik.agent.backends.InferenceParams
import com.llamatik.agent.core.backend.AssistantBackend
import com.llamatik.agent.core.backend.GenerationCallbacks
import com.llamatik.agent.core.backend.GenerationHandle
import com.llamatik.agent.core.backend.GenerationRequest
import com.llamatik.agent.core.testing.FakeBackend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class CliAppTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun call(name: String, vararg args: Pair<String, String>) =
        "<tool_call name=\"$name\">" + args.joinToString("") { "<arg name=\"${it.first}\">${it.second}</arg>" } + "</tool_call>"

    private fun handle(backend: AssistantBackend) =
        BackendHandle(backend, InferenceParams(contextSize = 4096, maxTokens = 512, threads = 1).toConfig("fake"), "fake backend")

    /** Each test keeps conversations and commands in its own folder, never in the real ~/.llamatik. */
    private val state by lazy { tmp.newFolder("state").toPath() }

    private fun app(options: CliOptions, terminal: Terminal, backend: AssistantBackend) =
        CliApp(options, terminal, state) { handle(backend) }

    private fun project(vararg files: Pair<String, String>): File {
        val root = tmp.newFolder("project")
        files.forEach { (path, text) -> File(root, path).apply { parentFile.mkdirs(); writeText(text) } }
        return root
    }

    @Test
    fun `help and version need no backend`() {
        val t = ScriptedTerminal()
        assertEquals(0, CliApp(CliOptions(help = true), t) { error("no backend expected") }.run())
        assertTrue(t.out.contains("Usage: llamatik"))
        val v = ScriptedTerminal()
        assertEquals(0, CliApp(CliOptions(version = true), v) { error("no backend expected") }.run())
        assertTrue(v.out.startsWith("llamatik "))
    }

    @Test
    fun `a missing model is a clear error and exit code 2`() {
        val t = ScriptedTerminal()
        val code = CliApp(CliOptions(prompt = "hi"), t) { throw com.llamatik.agent.backends.BackendException("No model to run.") }.run()
        assertEquals(2, code)
        assertTrue(t.err.contains("No model to run."))
    }

    @Test
    fun `a question prints the answer and the tools used`() {
        val root = project("src/Calc.kt" to "fun add(a: Int, b: Int) = a - b\n")
        val t = ScriptedTerminal()
        val backend = FakeBackend(call("read_file", "path" to "src/Calc.kt"), "The add function subtracts instead of adding, which is a bug.")
        val code = app(CliOptions(prompt = "what does src/Calc.kt do?", workDir = root.toPath()), t, backend).run()
        assertEquals(0, code)
        assertTrue(t.out.contains("Read(src/Calc.kt)"))
        assertTrue(t.out.contains("The add function subtracts instead of adding, which is a bug."))
    }

    @Test
    fun `an approved edit is written to disk after showing the diff`() {
        val root = project("src/Calc.kt" to "fun add(a: Int, b: Int) = a - b\n")
        val t = ScriptedTerminal("y")
        val backend = FakeBackend(call("write_file", "path" to "src/Calc.kt", "content" to "fun add(a: Int, b: Int) = a + b\n"), "Fixed add.")
        val code = app(CliOptions(prompt = "fix src/Calc.kt", workDir = root.toPath()), t, backend).run()
        assertEquals(0, code)
        assertEquals("fun add(a: Int, b: Int) = a + b\n", File(root, "src/Calc.kt").readText())
        assertTrue(t.out.contains("-fun add(a: Int, b: Int) = a - b"))
        assertTrue(t.out.contains("+fun add(a: Int, b: Int) = a + b"))
        assertTrue(t.out.contains("Updated src/Calc.kt"))
    }

    @Test
    fun `a declined edit leaves the file alone and the model is told`() {
        val root = project("src/Calc.kt" to "fun add(a: Int, b: Int) = a - b\n")
        val backend = FakeBackend(
            call("write_file", "path" to "src/Calc.kt", "content" to "fun add(a: Int, b: Int) = a + b\n"),
            "Understood, I left it unchanged.",
        )
        val t = ScriptedTerminal("n")
        app(CliOptions(prompt = "fix src/Calc.kt", workDir = root.toPath()), t, backend).run()
        assertEquals("fun add(a: Int, b: Int) = a - b\n", File(root, "src/Calc.kt").readText())
        assertTrue(backend.capturedRequests[1].messages.last().content.contains("declined"))
    }

    @Test
    fun `the agent explores over several steps and sees each result`() {
        val root = project("src/Calc.kt" to "fun add(a: Int, b: Int) = a - b\n")
        val backend = FakeBackend(
            "I'll look for it. " + call("search_code", "query" to "fun add"),
            call("read_file", "path" to "src/Calc.kt"),
            call("replace_in_file", "path" to "src/Calc.kt", "oldText" to "a - b", "newText" to "a + b"),
            "add now returns the sum.",
        )
        val t = ScriptedTerminal("y")
        assertEquals(0, app(CliOptions(prompt = "fix add", workDir = root.toPath()), t, backend).run())
        assertEquals("fun add(a: Int, b: Int) = a + b\n", File(root, "src/Calc.kt").readText())
        assertTrue(t.out.contains("● I'll look for it."))
        assertTrue(t.out.contains("Search(fun add)"))
        assertTrue(t.out.contains("Update(src/Calc.kt)"))
        assertTrue(t.out.contains("add now returns the sum."))
        // The read result reached the model in the next request.
        assertTrue(backend.capturedRequests[2].messages.last().content.contains("fun add(a: Int, b: Int) = a - b"))
        // Tool call XML is never shown to the user.
        assertFalse(t.out.contains("<tool_call"))
    }

    @Test
    fun `without a person to ask, edits are skipped rather than applied`() {
        val root = project("src/Calc.kt" to "old\n")
        val backend = FakeBackend(call("write_file", "path" to "src/Calc.kt", "content" to "class Calc\n"))
        val t = ScriptedTerminal(interactive = false) // no answers: end of input
        app(CliOptions(prompt = "fix src/Calc.kt", workDir = root.toPath()), t, backend).run()
        assertEquals("old\n", File(root, "src/Calc.kt").readText())
    }

    @Test
    fun `--yes applies edits without asking`() {
        val root = project("src/Calc.kt" to "old\n")
        val backend = FakeBackend(call("create_file", "path" to "src/New.kt", "content" to "class New\n"), "Created New.")
        val t = ScriptedTerminal()
        val code = app(CliOptions(prompt = "create src/New.kt", workDir = root.toPath(), yes = true), t, backend).run()
        assertEquals(0, code)
        assertEquals("class New\n", File(root, "src/New.kt").readText())
        assertTrue("nothing should have been asked", t.prompts.isEmpty())
    }

    @Test
    fun `a backend error is reported with exit code 1`() {
        val failing = object : AssistantBackend {
            override fun isModelLoaded() = true
            override fun selectedModelLabel() = "x"
            override fun generate(request: GenerationRequest, callbacks: GenerationCallbacks): GenerationHandle {
                callbacks.onError("model exploded", null)
                return object : GenerationHandle { override fun cancel() {}; override val isCancelled = false }
            }
        }
        val t = ScriptedTerminal()
        assertEquals(1, app(CliOptions(prompt = "hi", workDir = project().toPath()), t, failing).run())
        assertTrue(t.err.contains("model exploded"))
    }

    @Test
    fun `an interactive session answers several prompts, keeps context and understands slash commands`() {
        val root = project("README.md" to "# Demo\n")
        val backend = FakeBackend(
            "This project is a small demo used for testing the terminal agent.",
            "Yes, the readme only has a title and nothing else in it right now.",
        )
        val t = ScriptedTerminal("what is this project?", "/help", "is there a readme?", "/clear", "/bogus", "/yes", "/exit")
        val code = app(CliOptions(workDir = root.toPath()), t, backend).run()
        assertEquals(0, code)
        assertTrue(t.out.contains("small demo used for testing"))
        assertTrue(t.out.contains("readme only has a title"))
        assertTrue(t.out.contains("Conversation cleared."))
        assertTrue(t.out.contains("Unknown command: /bogus"))
        assertTrue(t.out.contains("Auto-approve is ON."))
        // The second task saw the first one in its history.
        val secondRequest = backend.capturedRequests[1]
        assertTrue(secondRequest.messages.any { it.content.contains("what is this project?") })
    }

    @Test
    fun `context shows where the window goes and grows with the conversation`() {
        val root = project("README.md" to "# Demo\n")
        val backend = FakeBackend("This project is a small demo used for testing the terminal agent.")
        val t = ScriptedTerminal("/context", "what is this project?", "/context", "/exit")
        assertEquals(0, app(CliOptions(workDir = root.toPath()), t, backend).run())
        assertTrue(t.out.contains("Context usage"))
        assertTrue(t.out.contains("System prompt"))
        assertTrue(t.out.contains("Free space"))
        assertTrue(t.out.contains("0 messages in the conversation"))
        assertTrue(t.out.contains("2 messages in the conversation"))
        assertFalse(t.out.contains("Unknown command"))
    }

    @Test
    fun `end of input leaves the session`() {
        val t = ScriptedTerminal()
        assertEquals(0, app(CliOptions(workDir = project().toPath()), t, FakeBackend()).run())
    }

    @Test
    fun `cancelling stops a running task`() {
        val started = CountDownLatch(1)
        val hanging = object : AssistantBackend {
            override fun isModelLoaded() = true
            override fun selectedModelLabel() = "slow"
            override fun generate(request: GenerationRequest, callbacks: GenerationCallbacks): GenerationHandle {
                started.countDown() // never completes
                return object : GenerationHandle { override fun cancel() {}; override val isCancelled = false }
            }
        }
        val t = ScriptedTerminal()
        val app = app(CliOptions(prompt = "think forever", workDir = project().toPath()), t, hanging)
        var code = -1
        val runner = Thread { code = app.run() }.also { it.start() }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        assertTrue(app.cancelCurrent())
        runner.join(5_000)
        assertFalse(runner.isAlive)
        assertEquals(1, code)
        assertTrue(t.out.contains("Cancelled."))
        assertFalse("nothing is running any more", app.cancelCurrent())
    }

    // ── Slash commands ───────────────────────────────────────────────────────

    @Test
    fun `compact replaces the conversation with a summary the next task sees`() {
        val root = project("README.md" to "# Demo\n")
        val backend = FakeBackend("The project is a demo.", "SUMMARY: the user asked what the project is; it is a demo.", "Yes, still a demo.")
        val t = ScriptedTerminal("what is this?", "/compact", "and now?", "/exit")
        assertEquals(0, app(CliOptions(workDir = root.toPath()), t, backend).run())
        assertTrue(t.out.contains("Compacted the conversation"))
        val last = backend.capturedRequests.last().messages
        assertTrue(last.any { it.content.contains("SUMMARY: the user asked") })
        assertFalse("the old turn is gone", last.any { it.content == "what is this?" })
    }

    @Test
    fun `a conversation can be resumed in a later session`() {
        val root = project("README.md" to "# Demo\n")
        val first = FakeBackend("It is a demo.")
        app(CliOptions(workDir = root.toPath()), ScriptedTerminal("what is this?", "/exit"), first).run()
        val second = FakeBackend("Still a demo.")
        val t = ScriptedTerminal("and what else?", "/exit")
        app(CliOptions(workDir = root.toPath(), resume = true), t, second).run()
        assertTrue(t.out.contains("Resumed"))
        assertTrue(second.capturedRequests[0].messages.any { it.content == "what is this?" })
    }

    @Test
    fun `resume lists earlier conversations and picks one by number`() {
        val root = project("README.md" to "# Demo\n")
        app(CliOptions(workDir = root.toPath()), ScriptedTerminal("first question", "/exit"), FakeBackend("a1")).run()
        app(CliOptions(workDir = root.toPath()), ScriptedTerminal("second question", "/exit"), FakeBackend("a2")).run()
        val backend = FakeBackend("a3")
        val t = ScriptedTerminal("/resume", "/resume 2", "next", "/exit")
        app(CliOptions(workDir = root.toPath()), t, backend).run()
        assertTrue(t.out.contains("1. second question"))
        assertTrue(t.out.contains("2. first question"))
        assertTrue(backend.capturedRequests[0].messages.any { it.content == "first question" })
    }

    @Test
    fun `undo puts back what the last task changed and removes what it created`() {
        val root = project("src/Calc.kt" to "old\n")
        val backend = FakeBackend(
            call("write_file", "path" to "src/Calc.kt", "content" to "new\n"),
            call("create_file", "path" to "src/New.kt", "content" to "class New\n"),
            "Done.",
        )
        val t = ScriptedTerminal("change things", "/undo", "/undo", "/exit")
        app(CliOptions(workDir = root.toPath(), yes = true), t, backend).run()
        assertEquals("old\n", File(root, "src/Calc.kt").readText())
        assertFalse(File(root, "src/New.kt").exists())
        assertTrue(t.out.contains("Undid the edits"))
        assertTrue(t.out.contains("No edits to undo."))
    }

    @Test
    fun `plan mode lets the agent look but not change anything`() {
        val root = project("src/Calc.kt" to "old\n")
        val backend = FakeBackend(call("write_file", "path" to "src/Calc.kt", "content" to "new\n"), "Plan: 1. change Calc.")
        val t = ScriptedTerminal("/plan", "fix calc", "/exit")
        app(CliOptions(workDir = root.toPath(), yes = true), t, backend).run()
        assertEquals("old\n", File(root, "src/Calc.kt").readText())
        assertTrue(backend.capturedRequests[1].messages.last().content.contains("plan mode is on"))
        assertTrue(t.prompts.any { it.contains("[plan]") })
    }

    @Test
    fun `the todo list is shown as the agent updates it`() {
        val root = project("README.md" to "# Demo\n")
        val backend = FakeBackend(call("todo_write", "todos" to "[x] read\n[~] edit\n[ ] test"), "All planned.")
        val t = ScriptedTerminal()
        app(CliOptions(prompt = "do a thing", workDir = root.toPath()), t, backend).run()
        assertTrue(t.out.contains("☒ read"))
        assertTrue(t.out.contains("◐ edit"))
        assertTrue(t.out.contains("☐ test"))
    }

    @Test
    fun `a note typed with hash is saved and reaches the next request`() {
        val root = project("README.md" to "# Demo\n")
        val backend = FakeBackend("ok")
        val t = ScriptedTerminal("#tests run with ./gradlew test", "hello", "/memory", "/exit")
        app(CliOptions(workDir = root.toPath()), t, backend).run()
        assertTrue(File(root, ".llamatik/memory.md").readText().contains("tests run with ./gradlew test"))
        assertTrue(backend.capturedRequests[0].systemPrompt.contains("tests run with ./gradlew test"))
        assertTrue(t.out.contains("- tests run with ./gradlew test"))
    }

    @Test
    fun `a command in dot llamatik commands runs as a prompt with its arguments`() {
        val root = project(".llamatik/commands/review.md" to "# Review code\nPlease review \$ARGUMENTS for bugs.")
        val backend = FakeBackend("Looks fine.")
        val t = ScriptedTerminal("/help", "/review src/Calc.kt", "/exit")
        app(CliOptions(workDir = root.toPath()), t, backend).run()
        assertTrue(t.out.contains("/review"))
        assertTrue(t.out.contains("Review code"))
        assertTrue(backend.capturedRequests[0].messages.last().content.contains("Please review src/Calc.kt for bugs."))
    }

    @Test
    fun `bang runs a command and tells the agent`() {
        val root = project("README.md" to "# Demo\n")
        val backend = FakeBackend("I see.")
        val t = ScriptedTerminal("!echo from-the-shell", "what happened?", "/exit")
        app(CliOptions(workDir = root.toPath()), t, backend).run()
        assertTrue(t.out.contains("from-the-shell"))
        assertTrue(backend.capturedRequests[0].messages.any { it.content.contains("from-the-shell") })
    }

    @Test
    fun `answering p saves the command so it is not asked again`() {
        val root = project("README.md" to "# Demo\n")
        val run = call("terminal_run", "command" to "./gradlew test")
        val backend = FakeBackend(run, "ran it.", run, "ran it again.")
        val t = ScriptedTerminal("p")
        app(CliOptions(prompt = "run it", workDir = root.toPath()), t, backend).run()
        assertTrue(File(root, ".llamatik/permissions.txt").readText().contains("shell: ./gradlew test"))
        val again = ScriptedTerminal() // no answers: a question would be declined
        val second = FakeBackend(run, "ran it.")
        app(CliOptions(prompt = "run it", workDir = root.toPath()), again, second).run()
        assertTrue(again.prompts.isEmpty())
        assertTrue(second.capturedRequests[1].messages.last().content.contains("Exit code"))
    }

    @Test
    fun `permissions can be added listed and removed`() {
        val root = project("README.md" to "# Demo\n")
        val t = ScriptedTerminal("/permissions add ./gradlew test", "/permissions", "/permissions remove 1", "/permissions", "/exit")
        app(CliOptions(workDir = root.toPath()), t, FakeBackend()).run()
        assertTrue(t.out.contains("1. ./gradlew test"))
        assertTrue(t.out.contains("Removed rule 1."))
        assertTrue(t.out.contains("No saved rules."))
    }

    @Test
    fun `status and diff report on the repository`() {
        val root = project("a.txt" to "one\n")
        fun git(vararg a: String) = ProcessBuilder("git", *a).directory(root).redirectErrorStream(true).start().also { it.inputStream.readBytes(); it.waitFor() }
        git("init", "-q"); git("-c", "user.email=t@t", "-c", "user.name=t", "add", "-A"); git("-c", "user.email=t@t", "-c", "user.name=t", "commit", "-q", "-m", "init")
        File(root, "a.txt").writeText("two\n")
        val t = ScriptedTerminal("/status", "/diff", "/exit")
        app(CliOptions(workDir = root.toPath()), t, FakeBackend()).run()
        assertTrue(t.out.contains("Modified:"))
        assertTrue(t.out.contains("+two"))
    }

    @Test
    fun `commit writes the message with the model and commits after approval`() {
        val root = project("a.txt" to "one\n")
        fun git(vararg a: String) = ProcessBuilder("git", "-c", "user.email=t@t", "-c", "user.name=t", *a).directory(root).redirectErrorStream(true).start().also { it.inputStream.readBytes(); it.waitFor() }
        git("init", "-q")
        // The app's own `git commit` needs an identity too; CI machines have no global one.
        git("config", "user.email", "t@t"); git("config", "user.name", "t")
        git("add", "-A"); git("commit", "-q", "-m", "init")
        File(root, "a.txt").writeText("two\n")
        val t = ScriptedTerminal("/commit", "y", "/exit")
        val code = app(CliOptions(workDir = root.toPath()), t, FakeBackend("Change a.txt to two")).run()
        assertEquals(0, code)
        val log = ProcessBuilder("git", "log", "--format=%s", "-1").directory(root).start().inputStream.readBytes().toString(Charsets.UTF_8).trim()
        assertEquals("Change a.txt to two", log)
    }

    @Test
    fun `tab completion offers commands and project files`() {
        val root = project("src/Calc.kt" to "x", "src/Main.kt" to "y", "build/out.txt" to "z", "README.md" to "r")
        assertEquals(listOf("@src/Calc.kt", "@src/Main.kt"), FileCompletion.complete(root.toPath(), "@src/", emptySet()))
        assertEquals(listOf("@src/"), FileCompletion.complete(root.toPath(), "@s", emptySet()))
        assertTrue(FileCompletion.complete(root.toPath(), "@", emptySet()).none { it.startsWith("@build") })
        assertTrue(FileCompletion.complete(root.toPath(), "@../", emptySet()).isEmpty())
    }
}

class CliConfigCommandTest {
    @get:org.junit.Rule val tmp = org.junit.rules.TemporaryFolder()

    @Test
    fun `config shows the settings in effect`() {
        val params = InferenceParams(contextSize = 32768, topK = 12, maxTokens = 512, threads = 1)
        val handle = BackendHandle(FakeBackend(), params.toConfig("fake"), "fake backend")
        val t = ScriptedTerminal("/config", "/exit")
        val options = CliOptions(workDir = tmp.newFolder().toPath(), configFiles = listOf("/x/settings.json"), configWarnings = listOf("f.json: unknown setting \"modle\" ignored"))
        CliApp(options, t) { handle }.run()
        assertTrue(t.out.contains("contextSize=32768"))
        assertTrue(t.out.contains("topK=12"))
        assertTrue(t.out.contains("/x/settings.json"))
        assertTrue(t.out.contains("unknown setting \"modle\""))
    }

}
