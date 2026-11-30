package com.llamatik.agent.core.agent

import com.llamatik.agent.core.host.AgentEnvironment
import com.llamatik.agent.core.tools.ToolCall
import com.llamatik.agent.core.tools.ToolExecutionContext
import com.llamatik.agent.core.tools.ToolResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SessionToolsTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun `the journal restores the state before the turn, even after several edits of one file`() {
        val root = tmp.newFolder()
        File(root, "a.txt").writeText("original")
        val env = AgentEnvironment.headless(root.toPath())
        val journal = EditJournal()
        journal.beginTurn()
        journal.record("a.txt", "original"); env.files.write("a.txt", "first")
        journal.record("a.txt", "first"); env.files.write("a.txt", "second")
        journal.record("new/b.txt", null); env.files.write("new/b.txt", "created")
        assertEquals(listOf("a.txt", "new/b.txt"), journal.pendingPaths())
        journal.undoLastTurn(env)
        assertEquals("original", File(root, "a.txt").readText())
        assertFalse(File(root, "new/b.txt").exists())
        assertFalse(journal.canUndo())
    }

    @Test
    fun `each turn is undone on its own`() {
        val root = tmp.newFolder()
        File(root, "a.txt").writeText("v0")
        val env = AgentEnvironment.headless(root.toPath())
        val journal = EditJournal()
        journal.beginTurn(); journal.record("a.txt", "v0"); env.files.write("a.txt", "v1")
        journal.beginTurn(); journal.record("a.txt", "v1"); env.files.write("a.txt", "v2")
        journal.undoLastTurn(env)
        assertEquals("v1", File(root, "a.txt").readText())
        journal.undoLastTurn(env)
        assertEquals("v0", File(root, "a.txt").readText())
    }

    @Test
    fun `the todo list reads the marks the model writes`() {
        val items = TodoList.parse("1. [x] read the build\n- [~] fix it\n* [ ] run tests\nwrite docs\n\n")
        assertEquals(
            listOf(TodoState.DONE, TodoState.IN_PROGRESS, TodoState.PENDING, TodoState.PENDING),
            items.map { it.state },
        )
        assertEquals("write docs", items.last().text)
        assertEquals("[x] read the build\n[~] fix it\n[ ] run tests\n[ ] write docs", TodoList.render(items))
    }

    @Test
    fun `plan mode refuses edits and commands only while it is on`() {
        var on = true
        val inner = object : ToolExecutor {
            override fun execute(call: ToolCall, context: ToolExecutionContext) = ToolResult(call.name, true, "ran")
            override fun listToolNames() = ""
            override fun dynamicToolNames() = emptySet<String>()
        }
        val executor = PlanModeToolExecutor(inner, { on })
        val ctx = ToolExecutionContext(AgentEnvironment.headless(tmp.newFolder().toPath()))
        assertFalse(executor.execute(ToolCall("write_file", emptyMap()), ctx).success)
        assertFalse(executor.execute(ToolCall("terminal_run", emptyMap()), ctx).success)
        assertTrue(executor.execute(ToolCall("read_file", emptyMap()), ctx).success)
        on = false
        assertTrue(executor.execute(ToolCall("write_file", emptyMap()), ctx).success)
    }
}
