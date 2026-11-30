package com.llamatik.cli

import com.llamatik.agent.core.host.WorkspacePolicy
import java.nio.file.Files
import java.nio.file.Path

/** Tab completion of `@path` mentions: the entries of one directory of the project, directories first. */
internal object FileCompletion {
    private const val MAX = 50

    fun complete(root: Path, word: String, userIgnored: Set<String>): List<String> {
        val typed = word.removePrefix("@")
        val dirPart = typed.substringBeforeLast('/', "")
        val prefix = typed.substringAfterLast('/')
        val dir = (if (dirPart.isEmpty()) root else root.resolve(dirPart)).normalize()
        if (!dir.startsWith(root) || !Files.isDirectory(dir)) return emptyList()
        val skip = WorkspacePolicy.ALWAYS_IGNORED_DIRS + userIgnored
        val entries = runCatching { Files.list(dir).use { it.toList() } }.getOrDefault(emptyList())
        return entries
            .filter { it.fileName.toString().startsWith(prefix, ignoreCase = true) }
            .filter { prefix.startsWith(".") || !it.fileName.toString().startsWith(".") }
            .filter { !(Files.isDirectory(it) && it.fileName.toString() in skip) }
            .sortedWith(compareBy({ !Files.isDirectory(it) }, { it.fileName.toString().lowercase() }))
            .take(MAX)
            .map { "@" + (if (dirPart.isEmpty()) "" else "$dirPart/") + it.fileName + if (Files.isDirectory(it)) "/" else "" }
    }
}
