package com.vozagent.app.domain.nlu

import com.vozagent.app.domain.model.AgentActionPlan
import com.vozagent.app.domain.model.UiScreenSnapshot

/**
 * Contract for converting natural-language Spanish speech into executable [AgentActionPlan]s.
 */
interface CommandInterpreter {
    suspend fun interpret(
        utterance: String,
        screenSnapshot: UiScreenSnapshot? = null
    ): AgentActionPlan?
}
