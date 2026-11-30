package com.llamatik.agent.core.session

import com.llamatik.agent.core.model.ChatRole
import com.llamatik.agent.core.model.ChatSession

/** A saved conversation, as listed for resuming. */
data class SessionInfo(val id: String, val title: String, val updated: Long, val messages: Int)

/**
 * Where a host keeps conversations so they can be resumed. The CLI writes JSON files; an IDE plugin would use
 * its own persistence. Implementations save only non-empty sessions and keep the list newest first.
 */
interface SessionStorage {
    fun save(chat: ChatSession)
    fun list(): List<SessionInfo>
    fun load(id: String): ChatSession?
}

object SessionTitle {
    private const val MAX = 60

    /** A title from the first thing the user said (first non-blank line, shortened). */
    fun of(chat: ChatSession): String {
        val first = chat.messages.firstOrNull { it.role == ChatRole.USER }?.content.orEmpty()
        val line = first.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim()
        return if (line.length > MAX) line.take(MAX - 1) + "…" else line.ifEmpty { "Conversation" }
    }
}
