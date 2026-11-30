package com.llamatik.cli

import java.io.ByteArrayOutputStream
import java.io.InputStream

/** Text piped into the program (`git diff | llamatik -p "review this"`). */
internal object PipedInput {
    /**
     * Reads [input] to its end and returns it (cut to [maxChars]), or null when there is none. At a terminal there
     * is none unless [force]. Piped input that has not produced a byte within [waitMs] is taken to be no input at
     * all (a parent process that left stdin open), unless [force]; once data has started it is read to the end.
     */
    fun read(input: InputStream, console: Boolean, force: Boolean, waitMs: Long = 1_500, maxChars: Int = 400_000): String? {
        if (console && !force) return null
        val buffer = ByteArrayOutputStream()
        val gotData = java.util.concurrent.atomic.AtomicBoolean(false)
        val reader = Thread {
            val chunk = ByteArray(8192)
            try {
                while (true) {
                    val n = input.read(chunk)
                    if (n < 0) break
                    synchronized(buffer) { buffer.write(chunk, 0, n) }
                    gotData.set(true)
                }
            } catch (_: Exception) {
                // a broken pipe ends the input
            }
        }.apply { isDaemon = true; start() }
        if (force) reader.join() else {
            reader.join(waitMs)
            if (reader.isAlive) { if (gotData.get()) reader.join() else return null }
        }
        val text = synchronized(buffer) { buffer.toString(Charsets.UTF_8) }
        return text.takeIf { it.isNotBlank() }?.let { if (it.length > maxChars) it.take(maxChars) + "\n[… cut]" else it }
    }
}
