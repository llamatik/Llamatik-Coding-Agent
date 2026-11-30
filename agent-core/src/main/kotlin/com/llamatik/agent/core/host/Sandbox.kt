package com.llamatik.agent.core.host

import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * Runs commands where they can write only inside the project (plus temp and build caches) and cannot reach the
 * network, using what the OS offers: macOS Seatbelt (`sandbox-exec`) or Linux `bwrap`. Loopback stays open so
 * build daemons keep working. When the OS offers nothing, commands are refused rather than run unprotected.
 */
object Sandbox {
    /** A [ShellRunner] for [root] inside the sandbox, or one that refuses every command and says why. */
    fun runner(root: String, home: String = System.getProperty("user.home")): ProcessShellRunner {
        val wrapper = wrapper(root, home)
        return if (wrapper != null) ProcessShellRunner(wrapper)
        else ProcessShellRunner(unavailable = "The sandbox is on but this system has neither sandbox-exec (macOS) nor bwrap (Linux), so commands are not run. Turn \"sandbox\" off to run them unprotected.")
    }

    /** Puts the sandbox in front of a command line; null when this system cannot provide one. */
    fun wrapper(root: String, home: String): ((List<String>) -> List<String>)? {
        val os = System.getProperty("os.name").lowercase()
        val realRoot = runCatching { Path.of(root).toRealPath().toString() }.getOrDefault(root)
        return when {
            os.contains("mac") && File("/usr/bin/sandbox-exec").canExecute() -> { cmd -> listOf("/usr/bin/sandbox-exec", "-p", seatbelt(realRoot, home)) + cmd }
            os.contains("linux") && onPath("bwrap") -> { cmd -> bwrap(realRoot, home) + cmd }
            else -> null
        }
    }

    internal fun seatbelt(root: String, home: String): String {
        val writable = listOf(root, "/private/tmp", "/private/var/folders", "/tmp", "/dev") +
            listOf(".gradle", ".m2", ".cache", ".kotlin", ".npm", ".konan").map { "$home/$it" }
        val allow = writable.joinToString(" ") { "(subpath \"${it.replace("\"", "")}\")" }
        return """
            (version 1)
            (allow default)
            (deny network*)
            (allow network* (remote ip "localhost:*") (local ip "localhost:*"))
            (allow network* (remote unix-socket) (local unix-socket))
            (deny file-write*)
            (allow file-write* $allow)
        """.trimIndent()
    }

    private fun bwrap(root: String, home: String): List<String> {
        val args = mutableListOf("bwrap", "--ro-bind", "/", "/", "--dev", "/dev", "--proc", "/proc", "--tmpfs", "/tmp", "--bind", root, root)
        for (cache in listOf(".gradle", ".m2", ".cache", ".kotlin", ".npm")) {
            val dir = Path.of(home, cache)
            if (Files.isDirectory(dir)) args += listOf("--bind", dir.toString(), dir.toString())
        }
        return args + listOf("--unshare-net", "--die-with-parent", "--chdir", root, "--")
    }

    private fun onPath(program: String): Boolean =
        System.getenv("PATH").orEmpty().split(File.pathSeparator).any { File(it, program).canExecute() }
}
