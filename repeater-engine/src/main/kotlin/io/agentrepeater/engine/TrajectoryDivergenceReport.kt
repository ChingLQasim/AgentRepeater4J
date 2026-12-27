package io.agentrepeater.engine

enum class DivergenceKind {
    UNEXPECTED_MUTATING_TOOL,
    UNRECORDED_READ_TOOL,
    MUTATING_ARGS_DRIFT,
    MISSING_EXPECTED_WRITE,
    OFFLINE_LLM_TURN_EXHAUSTED
}

enum class NodeAlignmentStatus {
    MATCHED,
    REORDERED,
    IDEMPOTENT_READ_REUSE,
    CHAOS_FAULT_INJECTED,
    ARGS_DRIFT,
    UNEXPECTED_TOOL,
    MISSING_WRITE
}

data class AlignmentEntry(
    val stepIndex: Int,
    val baselineNodeId: String?,
    val toolOrComponent: String,
    val mutating: Boolean,
    val status: NodeAlignmentStatus,
    val detail: String,
    val expectedCanonicalArgs: String? = null,
    val actualCanonicalArgs: String? = null
)

data class ExecutedToolCallRecord(
    val callId: String,
    val toolName: String,
    val mutating: Boolean,
    val canonicalArgsHash: String,
    val canonicalArgsJson: String,
    val failedWithChaosFault: Boolean = false
)

data class TrajectoryDivergenceReport(
    val cassetteId: String,
    val mode: ReplayMode,
    val converged: Boolean,
    val baselineLlmTurns: Int,
    val candidateLlmTurns: Int,
    val baselineTotalTokens: Int,
    val candidateTotalTokens: Int,
    val tokenDeltaPercent: Double,
    val alignments: List<AlignmentEntry>,
    val divergenceKind: DivergenceKind? = null,
    val divergenceSummary: String? = null
)

class TrajectoryDivergenceException(
    val kind: DivergenceKind,
    override val message: String,
    val alignmentEntry: AlignmentEntry? = null
) : RuntimeException(message)
