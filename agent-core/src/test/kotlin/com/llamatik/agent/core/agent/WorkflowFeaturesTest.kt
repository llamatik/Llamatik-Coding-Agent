package com.llamatik.agent.core.agent

import com.llamatik.agent.core.backend.BackendConfig
import com.llamatik.agent.core.host.AgentEnvironment
import com.llamatik.agent.core.host.AutoDeny
import com.llamatik.agent.core.host.NioWorkspaceFiles
import com.llamatik.agent.core.host.ProcessGitRunner
import com.llamatik.agent.core.host.ProcessShellRunner
import com.llamatik.agent.core.host.Sandbox
import com.llamatik.agent.core.host.ShellResult
import com.llamatik.agent.core.host.ShellRunner
import com.llamatik.agent.core.model.ChatMessage
import com.llamatik.agent.core.model.ChatRole
import com.llamatik.agent.core.model.ChatSession
import com.llamatik.agent.core.testing.FakeBackend
import com.llamatik.agent.core.tools.ToolCall
import com.llamatik.agent.core.tools.ToolExecutionContext
import com.llamatik.agent.core.tools.ToolResult
import com.llamatik.agent.core.tools.builtin.CodingTools
import com.llamatik.agent.core.tools.builtin.ToolListExecutor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WorkflowFeaturesTest {
    @get:Rule val tmp = TemporaryFolder()

    private val config = BackendConfig("m", 0.7, 512, 4096, 1, true, false, 512, 0, true)
    private val bigConfig = BackendConfig("m", 0.7, 512, 16384, 1, true, false, 512, 0, true)

    private fun call(name: String, vararg args: Pair<String, String>) =
        "<tool_call name=\"$name\">" + args.joinToString("") { "<arg name=\"${it.first}\">${it.second}</arg>" } + "</tool_call>"

    /** A shell that answers every command the same way and remembers what it was asked. */
    private class ScriptedShell(private val exit: Int, private val output: String = "") : ShellRunner {
        val commands = mutableListOf<String>()
        override fun run(command: String, cwd: String, timeoutMs: Long): ShellResult {
            commands += command
            return ShellResult(command, exit, if (exit == 0) output else "", if (exit == 0) "" else output, 1, exit == 0)
        }
        override fun lastOutput(command: String): ShellResult? = null
        override fun lastOutputAny(): ShellResult? = null
    }

    private fun env(root: File, shell: ShellRunner = ScriptedShell(0)): AgentEnvironment {
        val files = NioWorkspaceFiles(root.toPath())
        return AgentEnvironment(files, shell, ProcessGitRunner(files.rootPath), AutoDeny)
    }

    private fun project(vararg files: Pair<String, String>): File {
        val root = tmp.newFolder()
        files.forEach { (path, text) -> File(root, path).apply { parentFile.mkdirs(); writeText(text) } }
        return root
    }

    // ── Checks ───────────────────────────────────────────────────────────────

    @Test
    fun `diagnostics are reduced to file line and message, with paths relative to the project`() {
        val kotlinc = "e: file:///work/proj/src/A.kt:10:5 Unresolved reference: foo\nw: file:///work/proj/src/A.kt:3:1 Unused"
        assertEquals("src/A.kt:10: Unresolved reference: foo", EditChecks.digest(kotlinc, "/work/proj"))
        val javac = "src/B.java:7: error: ';' expected\n   int x\n          ^\n1 error"
        assertEquals("src/B.java:7: error: ';' expected", EditChecks.digest(javac, "/work/proj"))
        val plain = (1..50).joinToString("\n") { "line $it" }
        val tail = EditChecks.digest(plain, "/work/proj").lines()
        assertEquals(30, tail.size)
        assertEquals("line 50", tail.last())
    }

    @Test
    fun `checks fill in FILES and report passes and failures`() {
        val root = project()
        val shell = ScriptedShell(1, "e: file://${root.canonicalPath}/A.kt:1:1 boom")
        val checks = EditChecks(listOf("lint \$FILES", "build"), env(root, shell))
        val report = checks.run(listOf("A.kt", "B.kt"))
        assertEquals(listOf("lint A.kt B.kt", "build"), shell.commands)
        assertFalse(report.ok)
        assertTrue(report.summary.contains("A.kt:1: boom"))
        assertTrue(report.summary.contains("Fix what these checks report"))
        assertTrue(EditChecks(listOf("build"), env(root, ScriptedShell(0))).run(listOf("A.kt")).ok)
    }

    @Test
    fun `what the checks report reaches the model right after the edit`() {
        val root = project("A.kt" to "old\n")
        val environment = env(root, ScriptedShell(1, "A.kt:1: error: broken"))
        val executor = EditApplyingToolExecutor(ToolListExecutor(CodingTools.tools()), environment, review = { true })
        val backend = FakeBackend(call("write_file", "path" to "A.kt", "content" to "new\n"), "Fixed.")
        val seen = mutableListOf<EditChecks.Report>()
        val agent = CodingAgent(backend, environment, executor, CodingTools.specs, PromptSources.Empty, checks = EditChecks(listOf("build"), environment))
        agent.run(ChatSession(), "change A.kt", config, object : CodingListener { override fun onChecks(report: EditChecks.Report) { seen += report } })
        assertEquals("new\n", File(root, "A.kt").readText())
        assertEquals(1, seen.size)
        val second = backend.capturedRequests[1].messages.last().content
        assertTrue(second.contains("<checks>") && second.contains("A.kt:1: error: broken"))
    }

    // ── Repo map ─────────────────────────────────────────────────────────────

    @Test
    fun `the repo map lists what each source file declares and stays within its budget`() {
        val root = project(
            "src/Calc.kt" to "package x\nclass Calculator {\n    fun add(a: Int) = a\n}\nfun helper() {}\n",
            "src/deep/er/Util.kt" to "object Util\n",
            "README.md" to "# docs\n",
            "build/Gen.kt" to "class Generated\n",
        )
        val map = RepoMap.build(env(root).files, 2_000)
        assertTrue(map, map.contains("src/Calc.kt: Calculator, add, helper"))
        assertTrue(map.contains("src/deep/er/Util.kt: Util"))
        assertFalse("build output is not mapped", map.contains("Generated"))
        assertFalse("only source files are mapped", map.contains("README"))
        val many = project(*(1..200).map { "src/F$it.kt" to "class Thing$it\n" }.toTypedArray())
        val capped = RepoMap.build(env(many).files, 1_000)
        assertTrue(capped.length <= 1_000)
        assertTrue(capped.contains("more files"))
        assertEquals("", RepoMap.build(env(root).files, 100))
    }

    @Test
    fun `the system prompt carries the map only when the window is big enough`() {
        val root = project("src/Calc.kt" to "class Calculator\n")
        val agent = CodingAgent(FakeBackend(), env(root), ToolListExecutor(CodingTools.tools()), CodingTools.specs, PromptSources.Empty)
        assertTrue(agent.buildSystemPrompt(bigConfig).contains("src/Calc.kt: Calculator"))
        assertFalse("a 4K window has no room for it", agent.buildSystemPrompt(config).contains("Project map"))
        val off = CodingAgent(FakeBackend(), env(root), ToolListExecutor(CodingTools.tools()), CodingTools.specs, PromptSources.Empty, limits = CodingLimits(repoMapChars = 0))
        assertFalse(off.buildSystemPrompt(bigConfig).contains("Project map"))
        val usage = agent.contextUsage(ChatSession(), bigConfig)
        assertTrue(usage.map > 0)
    }

    // ── Auto-compact, steering, planner ──────────────────────────────────────

    @Test
    fun `a conversation that fills the context is compacted before the next task`() {
        val root = project()
        val backend = FakeBackend("SUMMARY of earlier work.", "Done now.")
        val agent = CodingAgent(backend, env(root), ToolListExecutor(CodingTools.tools()), CodingTools.specs, PromptSources.Empty)
        val session = ChatSession(messages = (1..8).map { ChatMessage(role = if (it % 2 == 1) ChatRole.USER else ChatRole.ASSISTANT, content = "x".repeat(2_000)) }.toMutableList())
        val notices = mutableListOf<String>()
        agent.run(session, "carry on", config, object : CodingListener { override fun onNotice(message: String) { notices += message } })
        assertTrue(notices.any { it.contains("compacting") })
        val task = backend.capturedRequests[1].messages
        assertTrue(task.any { it.content.contains("SUMMARY of earlier work.") })
        assertTrue(task.sumOf { it.content.length } < 4_000)
    }

    @Test
    fun `a short conversation is left alone, and auto-compact can be switched off`() {
        val root = project()
        val backend = FakeBackend("Fine.")
        val agent = CodingAgent(backend, env(root), ToolListExecutor(CodingTools.tools()), CodingTools.specs, PromptSources.Empty)
        agent.run(ChatSession(), "hi", config, object : CodingListener {})
        assertEquals(1, backend.capturedRequests.size)
        val big = ChatSession(messages = (1..8).map { ChatMessage(role = if (it % 2 == 1) ChatRole.USER else ChatRole.ASSISTANT, content = "x".repeat(2_000)) }.toMutableList())
        val never = FakeBackend("Fine.")
        CodingAgent(never, env(root), ToolListExecutor(CodingTools.tools()), CodingTools.specs, PromptSources.Empty, limits = CodingLimits(autoCompactAt = 0.0))
            .run(big, "hi", config, object : CodingListener {})
        assertEquals(1, never.capturedRequests.size)
    }

    @Test
    fun `a message typed while the agent works is read before its next request`() {
        val root = project("A.kt" to "x")
        val backend = FakeBackend(call("read_file", "path" to "A.kt"), "Done.")
        val agent = CodingAgent(backend, env(root), ToolListExecutor(CodingTools.tools()), CodingTools.specs, PromptSources.Empty)
        val control = RunControl()
        control.steer("also keep it short")
        agent.run(ChatSession(), "look at A.kt", config, object : CodingListener {}, control)
        assertTrue(backend.capturedRequests[0].messages.any { it.content == "The user adds, while you work: also keep it short" })
        assertTrue(control.drainSteering().isEmpty())
        control.steer("later")
        assertEquals(listOf("later"), control.drainSteering())
    }

    @Test
    fun `the planner model answers while planning and the main model otherwise`() {
        val root = project()
        val main = FakeBackend("main answer")
        val planner = FakeBackend("planner answer")
        var planning = true
        val agent = CodingAgent(main, env(root), ToolListExecutor(CodingTools.tools()), CodingTools.specs, PromptSources.Empty, planBackend = planner, usePlanBackend = { planning })
        agent.run(ChatSession(), "plan it", config, object : CodingListener {})
        assertEquals(1, planner.capturedRequests.size)
        assertEquals(0, main.capturedRequests.size)
        planning = false
        agent.run(ChatSession(), "do it", config, object : CodingListener {})
        assertEquals(1, main.capturedRequests.size)
    }

    // ── Roles, redo, imports ─────────────────────────────────────────────────

    @Test
    fun `a role has instructions and may restrict the tools`() {
        val profile = AgentProfiles.parse("reviewer", "---\ndescription: Reads code and finds bugs\ntools: read_file, search_code\n---\nYou review code. Do not change anything.")!!
        assertEquals("Reads code and finds bugs", profile.description)
        assertEquals(setOf("read_file", "search_code"), profile.tools)
        assertTrue(profile.prompt().contains("# Role: reviewer") && profile.prompt().contains("read_file, search_code"))
        assertEquals("Review things", AgentProfiles.parse("x", "# Review things\nbody")!!.description)
        assertEquals(null, AgentProfiles.parse("x", "---\ndescription: empty\n---\n"))

        val inner = object : ToolExecutor {
            override fun execute(call: ToolCall, context: ToolExecutionContext) = ToolResult(call.name, true, "ran")
            override fun listToolNames() = ""
            override fun dynamicToolNames() = emptySet<String>()
        }
        val restricted = ToolRestrictingExecutor(inner, { profile.tools })
        val ctx = ToolExecutionContext(env(project()))
        assertTrue(restricted.execute(ToolCall("read_file", emptyMap()), ctx).success)
        assertFalse(restricted.execute(ToolCall("write_file", emptyMap()), ctx).success)
        assertTrue(ToolRestrictingExecutor(inner, { null }).execute(ToolCall("write_file", emptyMap()), ctx).success)
    }

    @Test
    fun `profiles are read from directories and later ones win`() {
        val user = tmp.newFolder("u"); val proj = tmp.newFolder("p")
        File(user, "reviewer.md").writeText("user version")
        File(proj, "reviewer.md").writeText("project version")
        File(user, "Bad Name.md").writeText("ignored")
        val all = AgentProfiles(listOf(user.toPath(), proj.toPath())).all()
        assertEquals(setOf("reviewer"), all.keys)
        assertEquals("project version", all.getValue("reviewer").instructions)
    }

    @Test
    fun `redo puts back what undo took away, and a new edit forgets the redo`() {
        val root = project("a.txt" to "v0")
        val environment = env(root)
        val journal = EditJournal()
        journal.beginTurn(); journal.record("a.txt", "v0"); environment.files.write("a.txt", "v1")
        journal.record("b.txt", null); environment.files.write("b.txt", "created")
        journal.undoLastTurn(environment)
        assertEquals("v0", File(root, "a.txt").readText())
        assertFalse(File(root, "b.txt").exists())
        assertTrue(journal.canRedo())
        assertEquals(listOf("a.txt", "b.txt"), journal.redoPaths())
        journal.redoLastUndo(environment)
        assertEquals("v1", File(root, "a.txt").readText())
        assertEquals("created", File(root, "b.txt").readText())
        assertFalse(journal.canRedo())
        assertTrue("the redone turn can be undone again", journal.canUndo())
        journal.undoLastTurn(environment)
        assertEquals("v0", File(root, "a.txt").readText())
        journal.beginTurn(); journal.record("a.txt", "v0")
        assertFalse("a new edit makes the undone ones stale", journal.canRedo())
    }

    @Test
    fun `instructions can pull in other files with an at line`() {
        val root = project(
            "LLAMATIK.md" to "# Rules\nUse tabs.\n@docs/style.md\nEnd.\n",
            "docs/style.md" to "Always name tests with backticks.",
        )
        val block = FilePromptSources(env(root), "test").rulesPromptBlock()
        assertTrue(block.contains("[docs/style.md]\nAlways name tests with backticks."))
        assertTrue(block.contains("Use tabs.") && block.contains("End."))
        val missing = project("LLAMATIK.md" to "@nope.md\n")
        assertTrue(FilePromptSources(env(missing), "test").rulesPromptBlock().contains("@nope.md"))
    }

    @Test
    fun `a long instructions file is cut at the limit and says so`() {
        val root = project("LLAMATIK.md" to "a".repeat(100) + "TAIL")
        val cut = FilePromptSources(env(root), "test", maxInstructionChars = 50).rulesPromptBlock()
        assertFalse(cut.contains("TAIL"))
        assertTrue(cut.contains("LLAMATIK.md cut at 50 characters"))
        val whole = FilePromptSources(env(root), "test", maxInstructionChars = 500).rulesPromptBlock()
        assertTrue(whole.contains("TAIL") && !whole.contains("cut at"))
        assertEquals(2_000, CodingLimits().instructionChars)
    }

    // ── Sandbox ──────────────────────────────────────────────────────────────

    @Test
    fun `the sandbox allows writes in the project and refuses them elsewhere`() {
        val root = project()
        val home = System.getProperty("user.home")
        assumeTrue("no sandbox on this system", Sandbox.wrapper(root.canonicalPath, home) != null)
        val runner = Sandbox.runner(root.canonicalPath, home)
        val inside = File(root, "ok.txt")
        val outside = File(home, "llamatik-sandbox-test-${System.nanoTime()}.txt")
        try {
            assertTrue(runner.run("touch ${inside.path}", root.path, 20_000).succeeded)
            assertTrue(inside.exists())
            assertFalse(runner.run("touch ${outside.path}", root.path, 20_000).succeeded)
            assertFalse(outside.exists())
        } finally {
            outside.delete()
        }
    }

    @Test
    fun `without a sandbox to offer, commands are refused and say why`() {
        val runner = ProcessShellRunner(unavailable = "no sandbox here")
        val result = runner.run("echo hi", tmp.root.path, 5_000)
        assertFalse(result.succeeded)
        assertEquals("no sandbox here", result.stderr)
        assertNotEquals("hi", result.stdout.trim())
    }
}
