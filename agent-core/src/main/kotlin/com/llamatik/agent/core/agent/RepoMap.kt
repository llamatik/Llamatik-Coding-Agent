package com.llamatik.agent.core.agent

import com.llamatik.agent.core.host.WorkspaceFiles

/**
 * A compact map of the project for the system prompt: each source file with the names it declares. With it
 * the model knows where things are before it has made a single tool call, which matters most on small contexts.
 */
object RepoMap {
    private const val MAX_FILES = 1_500
    private const val MAX_READ = 400
    private const val NAMES_PER_FILE = 8
    private val SOURCE = setOf("kt", "kts", "java", "scala", "groovy", "swift", "dart", "go", "rs", "py", "rb", "php", "cs", "c", "cc", "cpp", "h", "hpp", "js", "jsx", "ts", "tsx", "vue", "svelte", "sh")
    private val DIRECTORY = Regex("""^(.*)/ {2}\(\d+ files\)$""")

    internal val DECLARATION = Regex("""^\s*((public|private|protected|internal|abstract|open|data|sealed|suspend|override|export|default|async|static|final|inline|actual|expect)\s+)*(class|object|interface|fun|def|function|struct|trait|impl|enum|func|type)\s+\w""")
    private val NAME = Regex("""(?:class|object|interface|fun|def|function|struct|trait|enum|func|type)\s+(?:<[^>]*>\s*)?([\w.]+)""")

    /** The map, at most [maxChars] long; empty when there is nothing to map or [maxChars] is too small to be useful. */
    fun build(files: WorkspaceFiles, maxChars: Int): String {
        if (maxChars < 400) return ""
        val paths = runCatching { allFiles(files) }.getOrDefault(emptyList())
            .filter { it.substringAfterLast('.', "").lowercase() in SOURCE }
            .sortedWith(compareBy({ it.count { c -> c == '/' } }, { it }))
            .take(MAX_READ)
        val entries = paths.mapNotNull { path ->
            val text = runCatching { files.read(path) }.getOrNull() ?: return@mapNotNull null
            val names = text.lineSequence().filter { DECLARATION.containsMatchIn(it) && indent(it) <= 4 }
                .mapNotNull { NAME.find(it)?.groupValues?.get(1) }.distinct().take(NAMES_PER_FILE).toList()
            if (names.isEmpty()) null else "$path: ${names.joinToString(", ")}"
        }
        if (entries.isEmpty()) return ""
        val header = "# Project map (source files and what they declare)\n"
        val footerRoom = 90
        val out = StringBuilder(header)
        var shown = 0
        for (entry in entries) {
            if (out.length + entry.length + 1 > maxChars - footerRoom) break
            out.appendLine(entry); shown++
        }
        if (shown < entries.size) out.append("… ${entries.size - shown} more files; use list_files / search_code to find them.")
        return out.toString().trimEnd()
    }

    private fun indent(line: String) = line.takeWhile { it == ' ' || it == '\t' }.length

    /** Every file of the project: the host lists the top levels as summaries ("dir/  (n files)") and deeper levels flat. */
    private fun allFiles(files: WorkspaceFiles): List<String> {
        val out = mutableListOf<String>()
        fun walk(dir: String?, depth: Int) {
            if (out.size >= MAX_FILES || depth > 6) return
            for (line in files.list(dir)) {
                val d = DIRECTORY.matchEntire(line)
                if (d != null) walk(d.groupValues[1], depth + 1) else out += line
            }
        }
        walk(null, 0)
        return out.distinct()
    }
}
