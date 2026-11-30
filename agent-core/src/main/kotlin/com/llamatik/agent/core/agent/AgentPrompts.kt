package com.llamatik.agent.core.agent

/** Prompts for the agent's modes and helper tasks, shared by every front end so they behave alike. */
object AgentPrompts {
    /** Added to the system prompt (see [CodingAgent]'s `extraInstructions`) while plan mode is on. */
    const val PLAN_MODE = "# Plan mode\nThe user wants a plan before anything changes. You may read, list and search, but editing files and running commands are switched off. " +
        "Look at what you need, then reply with a short numbered plan (which files change and how) and stop. Do not make the changes until the user says to go ahead."

    /** The task that has the agent write the project's instructions file. */
    const val INIT = "Look at this project (list_files, then read the README and the build files) and write LLAMATIK.md at the project root with create_file " +
        "(or improve it if it exists). Keep it under 40 lines: what the project is, how to build and test it, how the code is laid out, and any conventions you can see. " +
        "Only write what you actually saw in the files."

    const val COMMIT_SYSTEM = "You write git commit messages. From the changes you are given, write one message: a subject line of at most 72 characters in the imperative mood " +
        "(for example \"Add session resume\"), then, only if useful, a blank line and a short body. Reply with the message only: no quotes, no code fences, no explanation."
}
