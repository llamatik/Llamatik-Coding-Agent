package com.llamatik.cli

import com.llamatik.agent.core.agent.ContextUsage

/**
 * `/context`: a grid of the model's context window (each cell is an equal share of it) next to what fills
 * it, like Claude Code's. Filled cells are what the next request carries; the rest is free or kept for the reply.
 */
internal object ContextView {
    private const val COLS = 20
    private const val ROWS = 5

    private class Slice(val label: String, val tokens: Int, val glyph: String, val style: Style?)

    fun render(usage: ContextUsage, model: String, terminal: Terminal): String {
        val slices = listOf(
            Slice("System prompt", usage.system, "█", Style.CYAN),
            Slice("Tools", usage.tools, "█", Style.YELLOW),
            Slice("Project rules", usage.rules, "█", Style.GREEN),
            Slice("Memory", usage.memory, "█", Style.GREEN),
            Slice("User messages", usage.userMessages, "█", Style.BOLD),
            Slice("Assistant messages", usage.assistantMessages, "█", Style.RED),
            Slice("Tool results", usage.toolResults, "█", Style.YELLOW),
            Slice("Free space", usage.free, "░", Style.DIM),
            Slice("Reserved for reply", usage.reserved, "▒", Style.DIM),
        )
        val cells = cells(slices, usage.window, COLS * ROWS)
        val grid = (0 until ROWS).map { r ->
            (0 until COLS).joinToString(" ") { c -> cells[r * COLS + c].let { s -> s.style?.let { terminal.style(it, s.glyph) } ?: s.glyph } }
        }
        val pct = if (usage.window > 0) usage.used * 100.0 / usage.window else 0.0
        val side = buildList {
            add(terminal.style(Style.BOLD, "Context usage"))
            add(terminal.style(Style.DIM, model))
            add("${tokens(usage.used)} / ${tokens(usage.window)} tokens (${"%.1f".format(pct)}%)")
            add("")
            add(terminal.style(Style.DIM, "Estimated token counts"))
            slices.forEach { s ->
                val share = if (usage.window > 0) s.tokens * 100.0 / usage.window else 0.0
                add((s.style?.let { terminal.style(it, s.glyph) } ?: s.glyph) + " ${s.label}: ${tokens(s.tokens)} (${"%.1f".format(share)}%)")
            }
        }
        val out = StringBuilder()
        for (i in 0 until maxOf(grid.size, side.size)) {
            val left = grid.getOrNull(i) ?: " ".repeat(COLS * 2 - 1)
            out.append(left).append("   ").append(side.getOrNull(i) ?: "").append('\n')
        }
        out.append('\n').append(terminal.style(Style.DIM,
            "${usage.messageCount} messages in the conversation" +
                if (usage.trimmed > 0) "; about ${tokens(usage.trimmed)} tokens of it are shortened or left out of requests to fit" else ""))
        if (usage.free == 0) out.append('\n').append(terminal.style(Style.YELLOW, "The window is full: older turns are dropped on each request. /clear starts fresh."))
        return out.toString()
    }

    /** One slice per cell, in order; any used slice gets at least one cell, and the last one absorbs rounding. */
    private fun cells(slices: List<Slice>, window: Int, total: Int): List<Slice> {
        if (window <= 0) return List(total) { slices.last() }
        val counts = slices.map { s -> if (s.tokens <= 0) 0 else maxOf(1, Math.round(s.tokens.toDouble() / window * total).toInt()) }.toMutableList()
        // Free space absorbs the difference so the grid is always full.
        val freeIdx = slices.indexOfFirst { it.label == "Free space" }
        var diff = total - counts.sum()
        counts[freeIdx] = (counts[freeIdx] + diff).coerceAtLeast(0)
        diff = total - counts.sum()
        // Over-full (rounding up of small slices): take cells back from the largest slice.
        while (diff < 0) { val big = counts.indices.maxByOrNull { counts[it] }!!; counts[big]--; diff++ }
        return slices.indices.flatMap { i -> List(counts[i]) { slices[i] } }
    }

    private fun tokens(n: Int) = if (n >= 1000) "%.1fk".format(n / 1000.0) else n.toString()
}
