package com.llamatik.acp

import com.agentclientprotocol.common.Event
import com.agentclientprotocol.model.ContentBlock
import com.agentclientprotocol.model.PlanEntryStatus
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionModeId
import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.model.StopReason
import com.agentclientprotocol.model.ToolCallStatus
import com.llamatik.agent.core.testing.FakeBackend
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** What the ACP agent shares with the terminal: modes, slash commands, checklist, checks, sandbox, saved conversations. */
class AcpFeaturesTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun call(name: String, vararg args: Pair<String, String>) =
        "<tool_call name=\"$name\">" + args.joinToString("") { "<arg name=\"${it.first}\">${it.second}</arg>" } + "</tool_call>"

    private fun project(vararg files: Pair<String, String>): File {
        val root = tmp.newFolder("project").canonicalFile
        files.forEach { (path, text) -> File(root, path).apply { parentFile.mkdirs(); writeText(text) } }
        return root
    }

    private fun options(base: AcpOptions = AcpOptions()) = base.copy(stateDir = tmp.newFolder().toPath())

    private fun <T> test(block: suspend () -> T): T = runBlocking { withTimeout(60_000) { block() } }

    private suspend fun waitFor(what: String, condition: () -> Boolean) {
        repeat(100) { if (condition()) return; delay(50) }
        fail("timed out waiting for $what")
    }

    // ── Modes ────────────────────────────────────────────────────────────────

    @Test
    fun `the editor is offered the four modes and can switch between them`() = test {
        val root = project("A.kt" to "x")
        AcpConnection.open(options()) { AcpConnection.handle(FakeBackend()) }.use { acp ->
            val session = acp.newSession(root.path, FakeEditor())
            assertTrue(session.modesSupported)
            assertEquals(listOf("ask", "edits", "plan", "auto"), session.availableModes.map { it.id.value })
            assertEquals("ask", session.currentMode.value.value)
            session.setMode(SessionModeId("plan"))
            assertEquals("plan", session.currentMode.value.value)
        }
    }

    @Test
    fun `a session starts in the mode the options ask for`() = test {
        val root = project("A.kt" to "x")
        for ((opts, expected) in listOf(AcpOptions(autoApprove = true) to "auto", AcpOptions(acceptEdits = true) to "edits")) {
            AcpConnection.open(options(opts)) { AcpConnection.handle(FakeBackend()) }.use { acp ->
                assertEquals(expected, acp.newSession(root.path, FakeEditor()).currentMode.value.value)
            }
        }
    }

    @Test
    fun `plan mode lets the agent look but not change anything`() = test {
        val root = project("A.kt" to "old\n")
        val backend = FakeBackend(call("write_file", "path" to "A.kt", "content" to "new\n"), "Plan: 1. change A.kt to say new.")
        AcpConnection.open(options()) { AcpConnection.handle(backend) }.use { acp ->
            val editor = FakeEditor(buffers = mutableMapOf("$root/A.kt" to "old\n"), permissionAnswers = listOf("allow"))
            val session = acp.newSession(root.path, editor)
            session.setMode(SessionModeId("plan"))
            val turn = session.ask("change A.kt")
            assertTrue(editor.written.isEmpty())
            assertTrue("it never even asked", editor.permissionRequests.isEmpty())
            assertTrue(backend.capturedRequests[1].messages.last().content.contains("plan mode is on"))
            assertTrue(backend.capturedRequests[0].systemPrompt.contains("# Plan mode"))
            assertTrue(turn.message.startsWith("Plan: 1."))
        }
    }

    @Test
    fun `accept-edits applies edits without asking but still asks about commands`() = test {
        val root = project("A.kt" to "old\n")
        val backend = FakeBackend(call("write_file", "path" to "A.kt", "content" to "new\n"), call("terminal_run", "command" to "./gradlew test"), "Changed A.kt and ran the tests.")
        AcpConnection.open(options(AcpOptions(acceptEdits = true))) { AcpConnection.handle(backend) }.use { acp ->
            val editor = FakeEditor(buffers = mutableMapOf("$root/A.kt" to "old\n"), permissionAnswers = listOf("allow"))
            acp.newSession(root.path, editor).ask("change A.kt and test it")
            assertEquals(listOf("$root/A.kt" to "new\n"), editor.written)
            assertEquals("only the command was asked about", 1, editor.permissionRequests.size)
            assertTrue(editor.permissionRequests.single().first!!.contains("./gradlew test"))
        }
    }

    // ── Slash commands ───────────────────────────────────────────────────────

    @Test
    fun `the commands are advertised to the editor`() = test {
        val root = project(".llamatik/commands/review.md" to "# Review code\nReview \$ARGUMENTS")
        AcpConnection.open(options()) { AcpConnection.handle(FakeBackend()) }.use { acp ->
            val editor = FakeEditor()
            acp.newSession(root.path, editor)
            waitFor("the command list") { editor.updates.any { it is SessionUpdate.AvailableCommandsUpdate } }
            val names = editor.updates.filterIsInstance<SessionUpdate.AvailableCommandsUpdate>().last().availableCommands.map { it.name }
            assertTrue(names.containsAll(listOf("help", "context", "compact", "undo", "redo", "rewind", "commit", "mode", "plan", "review")))
        }
    }

    @Test
    fun `context and help are answered without asking the model`() = test {
        val root = project("A.kt" to "x")
        val backend = FakeBackend()
        AcpConnection.open(options()) { AcpConnection.handle(backend) }.use { acp ->
            val session = acp.newSession(root.path, FakeEditor())
            val context = session.ask("/context")
            assertEquals(StopReason.END_TURN, context.response.stopReason)
            assertTrue(context.message, context.message.contains("Context: about") && context.message.contains("System prompt"))
            val help = session.ask("/help")
            assertTrue(help.message.contains("/compact") && help.message.contains("/commit"))
            assertTrue(session.ask("/nope").message.contains("Unknown command: /nope"))
            assertTrue("none of that reached the model", backend.capturedRequests.isEmpty())
        }
    }

    @Test
    fun `a mode changed by a command is announced to the editor`() = test {
        val root = project("A.kt" to "x")
        AcpConnection.open(options()) { AcpConnection.handle(FakeBackend()) }.use { acp ->
            val turn = acp.newSession(root.path, FakeEditor()).ask("/plan")
            assertTrue(turn.message.startsWith("Plan mode ON"))
            val change = turn.updates.filterIsInstance<SessionUpdate.CurrentModeUpdate>().single()
            assertEquals("plan", change.currentModeId.value)
        }
    }

    @Test
    fun `init and your own commands run as tasks for the agent`() = test {
        val root = project(".llamatik/commands/review.md" to "# Review code\nPlease review \$ARGUMENTS for bugs.")
        val backend = FakeBackend("Looks fine.", call("create_file", "path" to "LLAMATIK.md", "content" to "# Demo\n"), "Wrote LLAMATIK.md for the project.")
        AcpConnection.open(options(AcpOptions(autoApprove = true))) { AcpConnection.handle(backend) }.use { acp ->
            val editor = FakeEditor()
            val session = acp.newSession(root.path, editor)
            assertEquals("Looks fine.", session.ask("/review A.kt").message)
            assertTrue(backend.capturedRequests[0].messages.last().content.contains("Please review A.kt for bugs."))
            session.ask("/init")
            assertTrue(backend.capturedRequests[1].messages.last().content.contains("LLAMATIK.md"))
            assertEquals("$root/LLAMATIK.md" to "# Demo\n", editor.written.last())
        }
    }

    @Test
    fun `undo through the editor puts the old text back`() = test {
        val root = project("A.kt" to "old\n")
        val backend = FakeBackend(call("write_file", "path" to "A.kt", "content" to "new\n"), "Changed A.kt as you asked.")
        AcpConnection.open(options(AcpOptions(autoApprove = true))) { AcpConnection.handle(backend) }.use { acp ->
            val editor = FakeEditor(buffers = mutableMapOf("$root/A.kt" to "old\n"))
            val session = acp.newSession(root.path, editor)
            session.ask("change A.kt")
            assertEquals("$root/A.kt" to "new\n", editor.written.last())
            val undo = session.ask("/undo")
            assertTrue(undo.message, undo.message.contains("restored A.kt"))
            assertEquals("$root/A.kt" to "old\n", editor.written.last())
            assertTrue(session.ask("/undo").message.contains("No edits to undo."))
        }
    }

    // ── Checklist and checks ─────────────────────────────────────────────────

    @Test
    fun `the agent's checklist becomes the editor's plan`() = test {
        val root = project("A.kt" to "x")
        val backend = FakeBackend(call("todo_write", "todos" to "[x] read\n[~] edit\n[ ] test"), "The checklist is set.")
        AcpConnection.open(options()) { AcpConnection.handle(backend) }.use { acp ->
            val turn = acp.newSession(root.path, FakeEditor()).ask("plan the work")
            val plan = turn.updates.filterIsInstance<SessionUpdate.PlanUpdate>().single()
            assertEquals(listOf("read", "edit", "test"), plan.entries.map { it.content })
            assertEquals(listOf(PlanEntryStatus.COMPLETED, PlanEntryStatus.IN_PROGRESS, PlanEntryStatus.PENDING), plan.entries.map { it.status })
        }
    }

    @Test
    fun `checks run after an edit and their result is shown and given to the model`() = test {
        val root = project("A.kt" to "old\n")
        val backend = FakeBackend(call("write_file", "path" to "A.kt", "content" to "new\n"), "Fixed.")
        val opts = options(AcpOptions(autoApprove = true, checks = listOf("./gradlew compileKotlin")))
        AcpConnection.open(opts) { AcpConnection.handle(backend) }.use { acp ->
            val editor = FakeEditor(buffers = mutableMapOf("$root/A.kt" to "old\n"), terminalOutput = "e: file://$root/A.kt:1:1 Unresolved reference", terminalExit = 1u)
            val turn = acp.newSession(root.path, editor).ask("change A.kt")
            val check = turn.updates.filterIsInstance<SessionUpdate.ToolCall>().single { it.title.startsWith("Checks") }
            assertEquals(ToolCallStatus.FAILED, check.status)
            assertEquals(listOf("./gradlew", "compileKotlin"), editor.terminalCommands.single())
            assertTrue(backend.capturedRequests[1].messages.last().content.contains("A.kt:1: Unresolved reference"))
        }
    }

    // ── Permissions, sandbox, planner ────────────────────────────────────────

    @Test
    fun `always allow on a command saves it for the project`() = test {
        val root = project("README.md" to "x\n")
        val run = call("terminal_run", "command" to "./gradlew test")
        AcpConnection.open(options()) { AcpConnection.handle(FakeBackend(run, "Ran it once and it passed.", run, "Ran it again and it passed.")) }.use { acp ->
            val editor = FakeEditor(permissionAnswers = listOf("always"))
            val session = acp.newSession(root.path, editor)
            session.ask("run the tests")
            assertTrue(File(root, ".llamatik/permissions.txt").readText().contains("shell: ./gradlew test"))
            session.ask("run them again")
            assertEquals("the second run was not asked about", 1, editor.permissionRequests.size)
            assertEquals(2, editor.terminalCommands.size)
        }
    }

    @Test
    fun `the sandbox keeps commands out of the editor's terminal`() = test {
        val root = project("README.md" to "x\n")
        val backend = FakeBackend(call("terminal_run", "command" to "./gradlew test"), "The command could not run here, as it is sandboxed.")
        AcpConnection.open(options(AcpOptions(autoApprove = true, sandbox = true))) { AcpConnection.handle(backend) }.use { acp ->
            val editor = FakeEditor()
            acp.newSession(root.path, editor).ask("run the tests")
            assertTrue(editor.terminalCommands.isEmpty())
            assertTrue(backend.capturedRequests[1].messages.last().content.contains("Exit code"))
        }
    }

    @Test
    fun `the planner model answers in plan mode and the main model otherwise`() = test {
        val root = project("A.kt" to "x")
        val main = FakeBackend("main answer given here.")
        val planner = FakeBackend("1. a plan from the planner model.")
        AcpConnection.open(options(), planner = { AcpConnection.handle(planner) }) { AcpConnection.handle(main) }.use { acp ->
            val session = acp.newSession(root.path, FakeEditor())
            session.setMode(SessionModeId("plan"))
            assertTrue(session.ask("how would you change A.kt?").message.startsWith("1. a plan"))
            session.setMode(SessionModeId("ask"))
            assertTrue(session.ask("go ahead").message.startsWith("main answer"))
            assertEquals(1, planner.capturedRequests.size)
            assertEquals(1, main.capturedRequests.size)
        }
    }

    // ── Saved conversations ──────────────────────────────────────────────────

    @Test
    fun `a conversation is listed, loaded again with its history replayed, and carried on`() = test {
        val root = project("README.md" to "x\n")
        val first = FakeBackend("It is a tiny demo project with one readme.")
        val state = options()
        var id = ""
        AcpConnection.open(state) { AcpConnection.handle(first) }.use { acp ->
            val session = acp.newSession(root.path, FakeEditor())
            id = session.sessionId.value
            session.ask("what is this project?")
            val listed = acp.client.listSessions(root.path).toList()
            assertEquals(listOf(id), listed.map { it.sessionId.value })
            assertEquals("what is this project?", listed.single().title)
        }
        val second = FakeBackend("Yes, as said it is a small demo.")
        AcpConnection.open(state) { AcpConnection.handle(second) }.use { acp ->
            val editor = FakeEditor()
            val session = acp.loadSession(root.path, id, editor)
            assertEquals(id, session.sessionId.value)
            val replayed = editor.updates
            assertTrue(replayed.filterIsInstance<SessionUpdate.UserMessageChunk>().any { (it.content as ContentBlock.Text).text == "what is this project?" })
            assertTrue(replayed.filterIsInstance<SessionUpdate.AgentMessageChunk>().any { (it.content as ContentBlock.Text).text.contains("tiny demo") })
            session.ask("is it big?")
            assertTrue(second.capturedRequests[0].messages.any { it.content == "what is this project?" })
        }
    }

    @Test
    fun `loading a conversation that was never saved fails with the reason`() = test {
        val root = project("A.kt" to "x")
        AcpConnection.open(options()) { AcpConnection.handle(FakeBackend()) }.use { acp ->
            val failure = runCatching { acp.loadSession(root.path, "nope", FakeEditor()) }.exceptionOrNull()
            assertTrue(failure != null && failure.toString().contains("No saved conversation nope"))
        }
    }

    @Test
    fun `new options are parsed and bad combinations are refused`() {
        val o = AcpArgs.parse(listOf("--accept-edits", "--sandbox", "--check", "a", "--check", "b", "--planner-server", "box"))
        assertTrue(o.acceptEdits && o.sandbox)
        assertEquals(listOf("a", "b"), o.checks)
        assertEquals("box", o.plannerServer); assertNull(o.plannerModel)
        assertFalse(AcpArgs.parse(emptyList()).sandbox)
        try { AcpArgs.parse(listOf("--planner-model", "a", "--planner-server", "b")); fail("expected a usage error") } catch (_: UsageException) {}
    }
}
