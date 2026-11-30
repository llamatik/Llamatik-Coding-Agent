package com.llamatik.cli

import com.llamatik.agent.core.agent.CodingListener
import java.util.Locale

/** What the model cost this session in time and tokens (`/stats`). */
internal class SessionStats {
    var tasks = 0; private set
    var requests = 0; private set
    var promptTokens = 0L; private set
    var generatedTokens = 0L; private set
    private var generationNanos = 0L
    private var waitNanos = 0L
    private var modelNanos = 0L
    private var taskNanos = 0L

    // The request in progress.
    private var startedAt = 0L
    private var firstTokenAt = 0L
    private var tokens = 0

    fun requestStarted() { startedAt = System.nanoTime(); firstTokenAt = 0; tokens = 0 }
    fun prompt(estimated: Int) { promptTokens += estimated }
    fun token(count: Int) { if (firstTokenAt == 0L) firstTokenAt = System.nanoTime(); tokens = count }
    fun requestEnded() {
        if (startedAt == 0L) return
        val end = System.nanoTime()
        requests++
        modelNanos += end - startedAt
        if (tokens > 0 && firstTokenAt > 0) {
            generatedTokens += tokens
            waitNanos += firstTokenAt - startedAt
            generationNanos += end - firstTokenAt
        }
        startedAt = 0
    }
    fun taskEnded(nanos: Long) { tasks++; taskNanos += nanos }

    val tokensPerSecond: Double get() = if (generationNanos > 0) generatedTokens / (generationNanos / 1e9) else 0.0
    val seconds: Double get() = taskNanos / 1e9

    fun render(): String {
        if (requests == 0) return "No requests yet."
        val avgWait = waitNanos / 1e9 / requests
        return listOf(
            "Tasks: $tasks · requests to the model: $requests",
            "Generated: ${"%,d".format(Locale.ROOT, generatedTokens)} tokens" + if (generationNanos > 0) " at ${"%.1f".format(Locale.ROOT, tokensPerSecond)} tokens/s (writing only)" else "",
            "Read: about ${"%,d".format(Locale.ROOT, promptTokens)} tokens of prompt · average wait before the first token ${"%.1f".format(Locale.ROOT, avgWait)} s",
            "Time: ${clock(taskNanos / 1e9)} in tasks, ${clock(modelNanos / 1e9)} of it in the model",
        ).joinToString("\n")
    }

    private fun clock(seconds: Double): String = "%d:%02d".format(Locale.ROOT, seconds.toLong() / 60, seconds.toLong() % 60)
}

/** Feeds a [SessionStats] from the agent's progress, passing everything on to [inner]. */
internal class StatsRecorder(private val stats: SessionStats, private val inner: CodingListener) : CodingListener by inner {
    override fun onPrompt(estimatedTokens: Int) { stats.prompt(estimatedTokens); inner.onPrompt(estimatedTokens) }
    override fun onGenerating(step: Int) { stats.requestStarted(); inner.onGenerating(step) }
    override fun onTokens(count: Int) { stats.token(count); inner.onTokens(count) }
    override fun onGenerated(step: Int) { stats.requestEnded(); inner.onGenerated(step) }
}
