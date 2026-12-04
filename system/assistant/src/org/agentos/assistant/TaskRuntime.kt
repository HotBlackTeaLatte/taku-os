package org.agentos.assistant

import java.io.File

internal object TaskRuntime {
    @JvmField val ROOT = File("/data/local/agentos/runtime")
    @JvmField val TASKS = File(ROOT, "tasks")
}
