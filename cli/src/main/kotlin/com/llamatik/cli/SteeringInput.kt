package com.llamatik.cli

/**
 * Turns the keys pressed while the agent works into actions: Enter sends what was typed, Backspace edits it, and
 * Esc stops the task (or, with something typed, first clears it). Arrow keys and other escape sequences are
 * swallowed, so they neither cancel nor end up in the message.
 */
internal class SteeringInput(
    private val onMessage: (String) -> Unit,
    private val onCancel: () -> Unit,
    /** Called with the text typed so far whenever it changes (shown next to the status line). */
    private val onTyped: (String) -> Unit,
) {
    private val typed = StringBuilder()

    /** Handles key [c]; [next] reads the byte after it, waiting up to the given milliseconds (-2 when none comes). */
    fun key(c: Int, next: (Long) -> Int) {
        when {
            c == ESC -> escape(next)
            c == '\n'.code || c == '\r'.code -> {
                val message = typed.toString().trim()
                typed.setLength(0)
                if (message.isNotEmpty()) onMessage(message)
            }
            c == 127 || c == 8 -> if (typed.isNotEmpty()) typed.setLength(typed.length - 1)
            c >= 32 -> typed.append(c.toChar())
        }
        onTyped(typed.toString())
    }

    private fun escape(next: (Long) -> Int) {
        val following = next(ESC_WAIT_MS)
        when {
            // A lone Esc: nothing follows it. First clear a half-typed message, else stop the task.
            following < 0 -> if (typed.isNotEmpty()) typed.setLength(0) else onCancel()
            following == ESC -> { typed.setLength(0); onCancel() } // Esc Esc
            following == '['.code || following == 'O'.code -> {
                // An arrow key, Home, a function key...: read up to its final byte and drop it all.
                repeat(MAX_SEQUENCE) {
                    val b = next(ESC_WAIT_MS)
                    if (b < 0 || b in 0x40..0x7E) return
                }
            }
            else -> {} // Alt plus a key: not a cancel
        }
    }

    private companion object {
        const val ESC = 27
        const val ESC_WAIT_MS = 50L
        const val MAX_SEQUENCE = 8
    }
}
