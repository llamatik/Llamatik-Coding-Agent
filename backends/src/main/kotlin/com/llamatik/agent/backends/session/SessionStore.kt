package com.llamatik.agent.backends.session

import com.google.gson.Gson
import com.llamatik.agent.core.model.ChatMessage
import com.llamatik.agent.core.model.ChatRole
import com.llamatik.agent.core.model.ChatSession
import com.llamatik.agent.core.session.SessionInfo
import com.llamatik.agent.core.session.SessionStorage
import com.llamatik.agent.core.session.SessionTitle
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** Conversations of one project, saved under `<state>/sessions/<project>/` so `/resume` and `--continue` can pick them up. */
class SessionStore(stateDir: Path, project: Path) : SessionStorage {

    private class StoredMessage(val role: String, val content: String, val toolName: String?, val timestamp: Long)
    private class Stored(val id: String, val title: String, val updated: Long, val messages: List<StoredMessage>)

    private val gson = Gson()
    private val dir: Path = stateDir.resolve("sessions").resolve(
        project.fileName?.toString().orEmpty().replace(Regex("[^A-Za-z0-9._-]"), "_") + "-" + hash(project.toAbsolutePath().normalize().toString()),
    )

    /** Saves [chat] (nothing when it is empty) and gives it a title from the first thing the user said. */
    override fun save(chat: ChatSession) {
        if (chat.messages.isEmpty()) return
        if (chat.title == "New Chat") chat.title = SessionTitle.of(chat)
        val stored = Stored(chat.id, chat.title, System.currentTimeMillis(), chat.messages.map { StoredMessage(it.role.name, it.content, it.toolName, it.timestamp) })
        runCatching {
            Files.createDirectories(dir)
            val target = dir.resolve("${chat.id}.json")
            val tmp = dir.resolve("${chat.id}.json.tmp")
            Files.writeString(tmp, gson.toJson(stored), StandardCharsets.UTF_8)
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
            prune()
        }
    }

    /** Newest first. */
    override fun list(): List<SessionInfo> = files().mapNotNull { read(it) }.sortedByDescending { it.updated }
        .map { SessionInfo(it.id, it.title, it.updated, it.messages.size) }

    override fun load(id: String): ChatSession? {
        val stored = read(dir.resolve("$id.json")) ?: return null
        val messages = stored.messages.mapNotNull { m ->
            val role = runCatching { ChatRole.valueOf(m.role) }.getOrNull() ?: return@mapNotNull null
            ChatMessage(role = role, content = m.content, timestamp = m.timestamp, toolName = m.toolName)
        }
        return ChatSession(id = stored.id, title = stored.title, messages = messages.toMutableList())
    }

    private fun files(): List<Path> = runCatching {
        Files.list(dir).use { s -> s.filter { it.fileName.toString().endsWith(".json") }.toList() }
    }.getOrDefault(emptyList())

    private fun read(file: Path): Stored? = runCatching { gson.fromJson(Files.readString(file), Stored::class.java) }.getOrNull()
        ?.takeIf { it.id.isNotBlank() && it.messages != null }

    private fun prune() {
        files().mapNotNull { f -> read(f)?.let { f to it.updated } }.sortedByDescending { it.second }.drop(MAX_SESSIONS)
            .forEach { runCatching { Files.deleteIfExists(it.first) } }
    }


    private companion object {
        const val MAX_SESSIONS = 50
        fun hash(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).take(4).joinToString("") { "%02x".format(it) }
    }
}
