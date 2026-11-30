package com.llamatik.cli

import com.llamatik.agent.core.host.Decision
import com.llamatik.agent.core.host.PermissionKind
import com.llamatik.agent.core.host.PermissionPrompt
import com.llamatik.agent.core.host.PermissionRules
import com.llamatik.agent.core.host.PermissionRequest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Asks on the terminal: `y` once, `a` always for this kind of action, anything else (including end of
 * input, e.g. when piped) declines. With auto-approve on nothing is asked.
 */
class TerminalPermissionPrompt(
    private val terminal: Terminal,
    autoApprove: Boolean = false,
    /** Commands remembered for this project; null keeps nothing between sessions. */
    private val rules: PermissionRules? = null,
) : PermissionPrompt {
    private val auto = AtomicBoolean(autoApprove)
    private val always = mutableSetOf<PermissionKind>()

    /** Edits are applied without asking (their diff is still shown); commands are still asked about. */
    @Volatile var acceptEdits: Boolean = false

    var autoApprove: Boolean
        get() = auto.get()
        set(value) = auto.set(value)

    override fun confirm(request: PermissionRequest): Decision {
        if (auto.get() || request.kind in always) return Decision.ALLOW_ONCE
        if (acceptEdits && request.kind == PermissionKind.EDIT) return Decision.ALLOW_ONCE
        val remembered = rules != null && request.kind == PermissionKind.SHELL && request.subject.isNotBlank()
        if (remembered && rules!!.allows(request.subject)) return Decision.ALLOW_ONCE
        if (request.detail.isNotBlank()) terminal.println(request.detail)
        val options = if (remembered) "y/N/a=always/p=always this command" else "y/N/a=always"
        val answer = terminal.readLine(terminal.style(Style.YELLOW, "${request.title} [$options] "), remember = false) ?: return Decision.DENY
        return when (answer.trim().lowercase()) {
            "y", "yes" -> Decision.ALLOW_ONCE
            "p" -> if (remembered) {
                rules!!.add(request.subject)
                terminal.println(terminal.style(Style.DIM, "· Saved: `${request.subject}` is always allowed in this project (/permissions to review)"))
                Decision.ALLOW_ALWAYS
            } else Decision.DENY
            "a", "always" -> { always += request.kind; Decision.ALLOW_ALWAYS }
            else -> Decision.DENY
        }
    }
}
