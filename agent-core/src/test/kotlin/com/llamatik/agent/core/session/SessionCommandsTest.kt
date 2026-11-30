package com.llamatik.agent.core.session

import com.llamatik.agent.core.agent.AgentProfiles
import com.llamatik.agent.core.agent.CodingAgent
import com.llamatik.agent.core.agent.CodingLimits
import com.llamatik.agent.core.agent.CodingListener
import com.llamatik.agent.core.agent.CodingOutcome
import com.llamatik.agent.core.agent.ContextUsage
import com.llamatik.agent.core.agent.FilePromptSources
import com.llamatik.agent.core.backend.BackendConfig
import com.llamatik.agent.core.commands.CustomCommands
import com.llamatik.agent.core.host.AgentEnvironment
import com.llamatik.agent.core.host.AutoDeny
import com.llamatik.agent.core.host.PermissionRequest
import com.llamatik.agent.core.model.ChatMessage
import com.llamatik.agent.core.model.ChatRole
import com.llamatik.agent.core.model.ChatSession
import com.llamatik.agent.core.testing.FakeBackend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SessionCommandsTest {
    @get:Rule val tmp = TemporaryFolder()

    private val config = BackendConfig("m", 0.7, 512, 4096, 1, true, false, 512, 0, true)

    private class MemoryStorage : SessionStorage {
        val saved = linkedMapOf<String, ChatSession>()
        override fun save(chat: ChatSession) { if (chat.messages.isNotEmpty()) saved[chat.id] = chat }
        override fun list() = saved.values.map { SessionInfo(it.id, SessionTitle.of(it), 0L, it.messages.size) }
        override fun load(id: String) = saved[id]
    }

    private class Setup(val commands: SessionCommands, val state: WorkState, val backend: FakeBackend, val root: File, val storage: MemoryStorage, val agent: CodingAgent)

    private fun setup(vararg replies: String, files: Map<String, String> = emptyMap(), answer: Boolean = true): Setup {
        val root = tmp.newFolder()
        files.forEach { (path, text) -> File(root, path).apply { parentFile.mkdirs(); writeText(text) } }
        val env = AgentEnvironment.headless(root.toPath())
        val state = WorkState()
        val backend = FakeBackend(*replies)
        val agent = WorkAgents.create(backend, env, state, FilePromptSources(env, "test"), CodingLimits(), AutoDeny, review = { true })
        val storage = MemoryStorage()
        val host = object : CommandHost { override fun confirm(request: PermissionRequest) = answer }
        val commands = SessionCommands(
            agent, env, state, host, { config }, storage,
            CustomCommands(listOf(File(root, ".llamatik/commands").toPath())),
            AgentProfiles(listOf(File(root, ".llamatik/agents").toPath())),
        )
        return Setup(commands, state, backend, root, storage, agent)
    }

    @Test
    fun `only slash commands the layer knows are handled`() {
        val s = setup()
        assertFalse(s.commands.run("hello there").handled)
        assertFalse(s.commands.run("/nothing-like-this").handled)
        assertTrue(s.commands.run("/stats").handled)
    }

    @Test
    fun `modes cycle, toggle and announce themselves`() {
        val s = setup()
        val seen = mutableListOf<ApprovalMode>()
        s.state.onModeChange { seen += it }
        assertTrue(s.commands.run("/mode").text.startsWith("Mode: edits."))
        assertTrue(s.commands.run("/mode").text.startsWith("Mode: plan."))
        s.commands.run("/plan")
        assertEquals("leaving plan returns to the mode before it", ApprovalMode.EDITS, s.state.mode)
        assertEquals("Auto-approve is ON.", s.commands.run("/yes").text)
        assertEquals("Auto-approve is off.", s.commands.run("/yes").text)
        assertTrue(s.commands.run("/mode bogus").text.startsWith("Modes:"))
        assertEquals(listOf(ApprovalMode.EDITS, ApprovalMode.PLAN, ApprovalMode.EDITS, ApprovalMode.AUTO, ApprovalMode.ASK), seen)
    }

    @Test
    fun `your own commands come back as prompts and appear in the catalog`() {
        val s = setup(files = mapOf(".llamatik/commands/review.md" to "# Review code\nReview \$ARGUMENTS"))
        val result = s.commands.run("/review A.kt")
        assertEquals("# Review code\nReview A.kt", result.prompt)
        assertTrue(s.commands.catalog().any { it.name == "review" && it.description == "Review code" })
        assertTrue(s.commands.catalog().map { it.name }.containsAll(listOf("compact", "undo", "commit", "context")))
        assertTrue(s.commands.run("/init").prompt!!.contains("LLAMATIK.md"))
    }

    @Test
    fun `a note is appended to the memory file and shown by memory`() {
        val s = setup()
        assertTrue(s.commands.run("/memory").text.startsWith("No notes yet"))
        s.commands.remember("tests run with ./gradlew test")
        s.commands.remember("use tabs")
        assertEquals("- tests run with ./gradlew test\n- use tabs\n", File(s.root, ".llamatik/memory.md").readText())
        assertTrue(s.commands.run("/memory").text.contains("- use tabs"))
        assertTrue(s.commands.remember("  ").text.startsWith("Type #"))
    }

    @Test
    fun `conversations are saved, listed and resumed through the storage`() {
        val s = setup()
        assertEquals("No saved conversations for this project yet.", s.commands.run("/resume").text)
        val chat = ChatSession(id = "c1", messages = mutableListOf(ChatMessage(role = ChatRole.USER, content = "first question"), ChatMessage(role = ChatRole.ASSISTANT, content = "an answer")))
        s.storage.save(chat)
        assertTrue(s.commands.run("/resume").text.contains("1. first question"))
        assertTrue(s.commands.run("/resume 1").text.startsWith("Resumed"))
        assertEquals("c1", s.state.chat.id)
        assertTrue(s.commands.run("/resume 9").text.startsWith("No conversation number 9"))
        assertTrue(s.commands.resumeLatest().text.startsWith("Resumed"))
        val none = SessionCommands(s.agent, AgentEnvironment.headless(s.root.toPath()), s.state, object : CommandHost { override fun confirm(request: PermissionRequest) = true }, { config })
        assertTrue(none.run("/resume").text.contains("not available"))
        assertTrue(none.run("/permissions").text.contains("not available"))
    }

    @Test
    fun `clear forgets the conversation and the checklist`() {
        val s = setup()
        s.state.chat.messages += ChatMessage(role = ChatRole.USER, content = "hi")
        s.state.todos.replace("[ ] one")
        assertEquals("Conversation cleared.", s.commands.run("/clear").text)
        assertTrue(s.state.chat.messages.isEmpty() && s.state.todos.items.isEmpty())
    }

    @Test
    fun `rewind forgets the last task and says so when there is none`() {
        val s = setup("The answer.")
        assertEquals("Nothing to rewind.", s.commands.run("/rewind").text)
        s.state.beginTask()
        s.agent.run(s.state.chat, "a question", config, object : CodingListener {})
        assertEquals(2, s.state.chat.messages.size)
        assertTrue(s.commands.run("/rewind chat").text.contains("Forgot the last task (2 messages)"))
        assertTrue(s.state.chat.messages.isEmpty())
        assertTrue(s.commands.run("/rewind sideways").text.startsWith("Say what to rewind"))
    }

    @Test
    fun `undo asks first and a no leaves the files alone`() {
        val s = setup(files = mapOf("A.kt" to "old"), answer = false)
        s.state.journal.beginTurn()
        s.state.journal.record("A.kt", "old")
        File(s.root, "A.kt").writeText("new")
        assertEquals("Nothing undone.", s.commands.run("/undo").text)
        assertEquals("new", File(s.root, "A.kt").readText())
    }

    @Test
    fun `plan mode does not push the agent to make a change it cannot make`() {
        val s = setup("Plan: change A.kt, then run the tests.")
        s.state.setMode(ApprovalMode.PLAN)
        val outcome = s.agent.run(s.state.chat, "change A.kt to say hello", config, object : CodingListener {})
        assertEquals(CodingOutcome.Done, outcome)
        assertEquals("one request, no nudge to act", 1, s.backend.capturedRequests.size)
    }

    @Test
    fun `the context window reads as plain text`() {
        val usage = ContextUsage(window = 4000, system = 400, tools = 300, rules = 0, memory = 0, map = 200, userMessages = 100, assistantMessages = 100, toolResults = 0, reserved = 1000, trimmed = 50, messageCount = 4)
        val text = SessionCommands.describe(usage)
        assertTrue(text, text.startsWith("Context: about 1100 of 4000 tokens used (27.5%), 4 messages."))
        assertTrue(text.contains("Project map: 200 (5.0%)") && text.contains("Free space: 1900"))
        assertFalse(text.contains("Memory"))
        assertTrue(text.contains("About 50 tokens"))
    }
}
