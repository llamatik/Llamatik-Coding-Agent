package com.llamatik.cli

/** Sends everything a person would read to stderr, so stdout stays clean for machine-readable output (`--output-format json`). */
internal class StderrTerminal(private val real: Terminal) : Terminal {
    override val interactive: Boolean get() = real.interactive
    override fun print(text: String) = real.error(text)
    override fun println(text: String) = real.error(text)
    override fun error(text: String) = real.error(text)
    override fun readLine(prompt: String): String? = real.readLine(prompt)
    override fun readLine(prompt: String, remember: Boolean): String? = real.readLine(prompt, remember)
    override fun style(kind: Style, text: String) = text
}
