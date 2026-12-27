package io.agentrepeater.engine

import io.agentrepeater.protocol.canonical.CanonicalJsonHasher

enum class ReplayMode {
    /**
     * Pure offline deterministic reproduction: LLM, RAG, and Tools are all replayed from the cassette.
     * Zero network calls, zero token cost, sub-50ms execution.
     */
    OFFLINE_STRICT,

    /**
     * Live candidate LLM / System Prompt evaluation against a frozen world-state snapshot:
     * LLM turns execute live, while RAG chunks and @Tool executions are virtualized from the cassette.
     */
    HYBRID_SHADOW,

    /**
     * Deterministic chaos fault injection on top of virtualized world state to verify retry bounds,
     * graceful degradation, and absence of infinite tool-call loops.
     */
    CHAOS_INJECT
}

data class ReplayConfig(
    val mode: ReplayMode = ReplayMode.OFFLINE_STRICT,
    val allowedLiveLlmHosts: Set<String> = emptySet(),
    val allowIdempotentReadReuse: Boolean = true,
    val enforceAllRecordedWritesCompleted: Boolean = true,
    val volatileArgKeys: Set<String> = CanonicalJsonHasher.DEFAULT_VOLATILE_KEYS
)
