package com.llamatik.agent.core.host

import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** Runs a program (a git command, the user's shell line) in [dir] and returns its exit code and combined output (-1 and a note when it cannot run or times out). */
object Processes {
    data class Result(val exitCode: Int, val output: String, val timedOut: Boolean = false)

    fun run(args: List<String>, dir: Path, input: String? = null, timeoutSeconds: Long = 120): Result = try {
        val process = ProcessBuilder(args).directory(dir.toFile()).redirectErrorStream(true).start()
        var text = ""
        val reader = Thread { text = process.inputStream.readBytes().toString(Charsets.UTF_8) }.apply { isDaemon = true; start() }
        process.outputStream.use { if (input != null) it.write(input.toByteArray()) }
        val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) process.destroyForcibly().waitFor()
        reader.join(2_000)
        Result(if (finished) process.exitValue() else -1, text, timedOut = !finished)
    } catch (e: Exception) {
        Result(-1, e.message ?: "could not run ${args.firstOrNull()}")
    }

    /** A line typed after `!`: run by the user's shell, so pipes and quotes work. */
    fun shell(command: String, dir: Path, timeoutSeconds: Long = 120): Result {
        val windows = System.getProperty("os.name").lowercase().contains("win")
        return run(if (windows) listOf("cmd", "/c", command) else listOf("sh", "-c", command), dir, null, timeoutSeconds)
    }
}
