package com.llamatik.agent.core.agent

import com.llamatik.agent.core.commands.CustomCommands
import com.llamatik.agent.core.host.AgentEnvironment
import com.llamatik.agent.core.host.AutoDeny
import com.llamatik.agent.core.host.NioWorkspaceFiles
import com.llamatik.agent.core.host.PermissionRules
import com.llamatik.agent.core.host.ProcessGitRunner
import com.llamatik.agent.core.host.ProcessShellRunner
import com.llamatik.agent.core.host.WorkspaceFiles
import com.llamatik.agent.core.model.ChatMessage
import com.llamatik.agent.core.model.ChatRole
import com.llamatik.agent.core.model.ChatSession
import com.llamatik.agent.core.session.SessionTitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SharedFeaturesTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun `permission rules match exact commands and prefixes but never chained commands`() {
        assertTrue(PermissionRules.matches("./gradlew test", "./gradlew test"))
        assertFalse(PermissionRules.matches("./gradlew test", "./gradlew test --info"))
        assertTrue(PermissionRules.matches("git log*", "git log --oneline -5"))
        for (chained in listOf("git log; rm -rf x", "git log && make", "git log | sh", "git log `id`", "git log \$(id)", "git log > out", "git log\nrm x")) {
            assertFalse(chained, PermissionRules.matches("git log*", chained))
        }
    }

    @Test
    fun `permission rules are saved, listed and removed through the file`() {
        val rules = PermissionRules(tmp.newFolder().toPath().resolve("p/permissions.txt"))
        rules.add("./gradlew test"); rules.add("git status*"); rules.add("./gradlew test")
        assertEquals(listOf("./gradlew test", "git status*"), rules.commands())
        assertTrue(rules.allows("git status -s"))
        assertTrue(rules.remove(0))
        assertFalse(rules.allows("./gradlew test"))
        assertFalse(rules.remove(5))
    }

    @Test
    fun `custom commands later directories win and arguments are substituted`() {
        val user = tmp.newFolder("user"); val project = tmp.newFolder("project")
        File(user, "review.md").writeText("# Review\nuser version")
        File(project, "review.md").writeText("# Review code\nCheck \$ARGUMENTS now")
        File(project, "Bad Name.md").writeText("ignored")
        val commands = CustomCommands(listOf(user.toPath(), project.toPath()))
        val review = commands.all().getValue("review")
        assertEquals(setOf("review"), commands.all().keys)
        assertEquals("Review code", review.description)
        assertTrue(commands.prompt(review, "a.kt").contains("Check a.kt now"))
        val plain = CustomCommands.Command("x", "x", "do it")
        assertEquals("do it\n\nextra", commands.prompt(plain, "extra"))
    }

    @Test
    fun `commit messages lose the fences and quotes models add`() {
        assertEquals("Add resume", CommitMessages.clean("```\nAdd resume\n```"))
        assertEquals("Add resume", CommitMessages.clean("\"Add resume\""))
        assertEquals("Fix\n\nBody", CommitMessages.clean("Fix\n\nBody"))
    }

    @Test
    fun `session titles come from the first user message`() {
        val chat = ChatSession(messages = mutableListOf(ChatMessage(role = ChatRole.USER, content = "\n  fix the login bug  \nmore")))
        assertEquals("fix the login bug", SessionTitle.of(chat))
        assertEquals("Conversation", SessionTitle.of(ChatSession()))
        assertEquals(60, SessionTitle.of(ChatSession(messages = mutableListOf(ChatMessage(role = ChatRole.USER, content = "x".repeat(200))))).length)
    }

    @Test
    fun `the workspace can tell whether a file exists and delete it, but not outside the project`() {
        val root = tmp.newFolder("proj")
        File(root, "a.txt").writeText("x")
        val files = NioWorkspaceFiles(root.toPath())
        assertTrue(files.exists("a.txt"))
        assertFalse(files.exists("missing.txt"))
        assertFalse("a directory is not a file", files.exists("."))
        files.delete("a.txt"); files.delete("a.txt")
        assertFalse(File(root, "a.txt").exists())
        val outside = File(tmp.root, "outside.txt").apply { writeText("keep") }
        runCatching { files.delete("../outside.txt") }
        assertTrue(outside.exists())
    }

    /** A host that implements neither exists nor delete, like an older plugin. */
    private fun limitedHost(root: File): AgentEnvironment {
        val nio = NioWorkspaceFiles(root.toPath())
        val files = object : WorkspaceFiles by nio {
            override fun exists(path: String): Boolean = throw UnsupportedOperationException()
            override fun delete(path: String): Unit = throw UnsupportedOperationException()
        }
        return AgentEnvironment(files, ProcessShellRunner(), ProcessGitRunner(files.rootPath), AutoDeny)
    }

    @Test
    fun `undo still restores content on a host that cannot delete or check existence`() {
        val root = tmp.newFolder("limited")
        File(root, "a.txt").writeText("original")
        val env = limitedHost(root)
        val journal = EditJournal()
        journal.beginTurn()
        journal.record("a.txt", "original"); env.files.write("a.txt", "changed")
        journal.record("new.txt", null); env.files.write("new.txt", "agent text")
        journal.undoLastTurn(env)
        assertEquals("original", File(root, "a.txt").readText())
        assertEquals("the created file is emptied, never left with the agent's content", "", File(root, "new.txt").readText())
    }
}
