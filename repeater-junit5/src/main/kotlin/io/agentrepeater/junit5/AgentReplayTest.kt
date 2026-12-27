package io.agentrepeater.junit5

import io.agentrepeater.engine.ReplayMode
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

/**
 * Marks a JUnit 5 test method as an AgentRepeater4J virtualized replay test and injects a
 * configured [io.agentrepeater.engine.ReplaySession] (or [io.agentrepeater.protocol.model.AgentCassette]).
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
@Test
@ExtendWith(AgentReplayExtension::class)
annotation class AgentReplayTest(
    val cassette: String,
    val mode: ReplayMode = ReplayMode.OFFLINE_STRICT,
    val allowedLiveLlmHosts: Array<String> = [],
    val allowIdempotentReadReuse: Boolean = true,
    val enforceAllRecordedWritesCompleted: Boolean = true
)
