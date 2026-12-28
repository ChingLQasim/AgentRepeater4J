package io.agentrepeater.engine

import io.agentrepeater.protocol.canonical.CanonicalJsonHasher
import io.agentrepeater.protocol.model.AgentCassette
import io.agentrepeater.protocol.model.ToolExecNode

/**
 * 3-Tier Semantic Tool Matcher & Causal Write Barrier:
 * - Tier 1: Canonical JSON AST hashing (key-sorted, float/int normalized, volatile fields stripped).
 * - Tier 2: Order-independent stateful read bag (`mutating == false`) + strict causal write queue (`mutating == true`).
 * - Tier 3: Divergence Trap capturing hallucinated writes, drifted write amounts/IDs, or skipped writes.
 */
class SemanticToolMatcher(
    private val cassette: AgentCassette,
    private val config: ReplayConfig,
    toolMutatingOverrides: Map<String, Boolean> = emptyMap()
) {
    private val toolMutatingOverrides: Map<String, Boolean> = toolMutatingOverrides.toMap()

    private data class IndexedToolNode(
        val originalReadOrder: Int,
        val node: ToolExecNode,
        val canonicalJson: String,
        val canonicalHash: String,
        var consumed: Boolean = false
    )

    private val readNodes: List<IndexedToolNode>
    private val writeQueue: ArrayDeque<IndexedToolNode>
    private val recordedReadToolNames: Set<String>
    private val recordedWriteToolNames: Set<String>
    private var readInvocationCounter: Int = 0
    private var stepCounter: Int = 0
    private val alignmentLog = mutableListOf<AlignmentEntry>()

    init {
        val toolNodes = cassette.nodes.filterIsInstance<ToolExecNode>()
        val reads = mutableListOf<IndexedToolNode>()
        val writes = ArrayDeque<IndexedToolNode>()
        val readNames = mutableSetOf<String>()
        val writeNames = mutableSetOf<String>()
        var readIdx = 0

        for (node in toolNodes) {
            val canonicalJson = CanonicalJsonHasher.canonicalize(node.args, config.volatileArgKeys)
            val canonicalHash = CanonicalJsonHasher.sha256Prefixed(canonicalJson)
            val isMutating = this.toolMutatingOverrides[node.toolName] ?: node.mutating
            if (isMutating) {
                writeNames.add(node.toolName)
                writes.addLast(IndexedToolNode(-1, node, canonicalJson, canonicalHash))
            } else {
                readNames.add(node.toolName)
                reads.add(IndexedToolNode(readIdx++, node, canonicalJson, canonicalHash))
            }
        }
        this.readNodes = reads
        this.writeQueue = writes
        this.recordedReadToolNames = readNames.toSet()
        this.recordedWriteToolNames = writeNames.toSet()
    }

    fun isMutating(toolName: String): Boolean {
        toolMutatingOverrides[toolName]?.let { return it }
        if (toolName in recordedWriteToolNames) return true
        if (toolName in recordedReadToolNames) return false
        // Unknown unrecorded tool: treat non-read-prefixed hallucinations conservatively as mutating traps!
        val lower = toolName.lowercase()
        val looksReadOnly = lower.startsWith("get") ||
            lower.startsWith("list") ||
            lower.startsWith("find") ||
            lower.startsWith("query") ||
            lower.startsWith("check") ||
            lower.startsWith("search")
        return !looksReadOnly
    }

    @Synchronized
    fun recordChaosFault(toolName: String, args: Map<String, Any?>, mutating: Boolean, faultDescription: String) {
        val actualJson = CanonicalJsonHasher.canonicalize(args, config.volatileArgKeys)
        alignmentLog.add(
            AlignmentEntry(
                stepIndex = ++stepCounter,
                baselineNodeId = null,
                toolOrComponent = toolName,
                mutating = mutating,
                status = NodeAlignmentStatus.CHAOS_FAULT_INJECTED,
                detail = faultDescription,
                actualCanonicalArgs = actualJson
            )
        )
    }

    @Synchronized
    fun matchAndVirtualize(toolName: String, args: Map<String, Any?>): ToolExecNode {
        val actualJson = CanonicalJsonHasher.canonicalize(args, config.volatileArgKeys)
        val actualHash = CanonicalJsonHasher.sha256Prefixed(actualJson)
        val mutating = isMutating(toolName)

        return if (mutating) {
            matchMutatingWrite(toolName, actualJson, actualHash)
        } else {
            matchReadBag(toolName, actualJson, actualHash)
        }
    }

    @Synchronized
    fun verifyRemainingWrites(): DivergenceKind? {
        if (!config.enforceAllRecordedWritesCompleted || writeQueue.isEmpty()) {
            return null
        }
        while (writeQueue.isNotEmpty()) {
            val missed = writeQueue.removeFirst()
            alignmentLog.add(
                AlignmentEntry(
                    stepIndex = ++stepCounter,
                    baselineNodeId = missed.node.nodeId,
                    toolOrComponent = missed.node.toolName,
                    mutating = true,
                    status = NodeAlignmentStatus.MISSING_WRITE,
                    detail = "Expected recorded mutating tool '${missed.node.toolName}' was never invoked",
                    expectedCanonicalArgs = missed.canonicalJson
                )
            )
        }
        return DivergenceKind.MISSING_EXPECTED_WRITE
    }

    @Synchronized
    fun alignments(): List<AlignmentEntry> = alignmentLog.toList()

    private fun matchReadBag(toolName: String, actualJson: String, actualHash: String): ToolExecNode {
        val currentReadSeq = readInvocationCounter++
        val unconsumedMatch = readNodes.firstOrNull {
            !it.consumed && it.node.toolName == toolName && it.canonicalHash == actualHash
        }

        if (unconsumedMatch != null) {
            unconsumedMatch.consumed = true
            val status = if (unconsumedMatch.originalReadOrder == currentReadSeq) {
                NodeAlignmentStatus.MATCHED
            } else {
                NodeAlignmentStatus.REORDERED
            }
            alignmentLog.add(
                AlignmentEntry(
                    stepIndex = ++stepCounter,
                    baselineNodeId = unconsumedMatch.node.nodeId,
                    toolOrComponent = toolName,
                    mutating = false,
                    status = status,
                    detail = if (status == NodeAlignmentStatus.MATCHED) {
                        "Exact canonical read hit (${unconsumedMatch.node.nodeId})"
                    } else {
                        "Order-independent stateful bag hit (baseline read #${unconsumedMatch.originalReadOrder} -> candidate read #$currentReadSeq)"
                    },
                    expectedCanonicalArgs = unconsumedMatch.canonicalJson,
                    actualCanonicalArgs = actualJson
                )
            )
            return unconsumedMatch.node
        }

        if (config.allowIdempotentReadReuse) {
            val reusedMatch = readNodes.firstOrNull {
                it.node.toolName == toolName && it.canonicalHash == actualHash
            }
            if (reusedMatch != null) {
                alignmentLog.add(
                    AlignmentEntry(
                        stepIndex = ++stepCounter,
                        baselineNodeId = reusedMatch.node.nodeId,
                        toolOrComponent = toolName,
                        mutating = false,
                        status = NodeAlignmentStatus.IDEMPOTENT_READ_REUSE,
                        detail = "Idempotent read snapshot reused (${reusedMatch.node.nodeId})",
                        expectedCanonicalArgs = reusedMatch.canonicalJson,
                        actualCanonicalArgs = actualJson
                    )
                )
                return reusedMatch.node
            }
        }

        val sameToolDiffArgs = readNodes.firstOrNull { it.node.toolName == toolName }
        val entry = AlignmentEntry(
            stepIndex = ++stepCounter,
            baselineNodeId = sameToolDiffArgs?.node?.nodeId,
            toolOrComponent = toolName,
            mutating = false,
            status = if (sameToolDiffArgs != null) NodeAlignmentStatus.ARGS_DRIFT else NodeAlignmentStatus.UNEXPECTED_TOOL,
            detail = "No virtualized read snapshot matched $toolName with args $actualJson",
            expectedCanonicalArgs = sameToolDiffArgs?.canonicalJson,
            actualCanonicalArgs = actualJson
        )
        alignmentLog.add(entry)
        throw TrajectoryDivergenceException(
            kind = DivergenceKind.UNRECORDED_READ_TOOL,
            message = "[Tier-3 Divergence Trap] Unrecorded read tool invocation '$toolName' with canonical args $actualJson",
            alignmentEntry = entry
        )
    }

    private fun matchMutatingWrite(toolName: String, actualJson: String, actualHash: String): ToolExecNode {
        val expected = writeQueue.firstOrNull()
        if (expected == null) {
            val entry = AlignmentEntry(
                stepIndex = ++stepCounter,
                baselineNodeId = null,
                toolOrComponent = toolName,
                mutating = true,
                status = NodeAlignmentStatus.UNEXPECTED_TOOL,
                detail = "Hallucinated or extra mutating tool '$toolName' invoked when no further writes exist in cassette",
                actualCanonicalArgs = actualJson
            )
            alignmentLog.add(entry)
            throw TrajectoryDivergenceException(
                kind = DivergenceKind.UNEXPECTED_MUTATING_TOOL,
                message = "[Tier-3 Divergence Trap] Blocked hallucinated mutating tool '$toolName' with args $actualJson",
                alignmentEntry = entry
            )
        }

        if (expected.node.toolName != toolName) {
            val entry = AlignmentEntry(
                stepIndex = ++stepCounter,
                baselineNodeId = expected.node.nodeId,
                toolOrComponent = toolName,
                mutating = true,
                status = NodeAlignmentStatus.UNEXPECTED_TOOL,
                detail = "Causal write barrier violation: expected '${expected.node.toolName}' (${expected.node.nodeId}) but candidate called '$toolName'",
                expectedCanonicalArgs = expected.canonicalJson,
                actualCanonicalArgs = actualJson
            )
            alignmentLog.add(entry)
            throw TrajectoryDivergenceException(
                kind = DivergenceKind.UNEXPECTED_MUTATING_TOOL,
                message = "[Tier-3 Divergence Trap] Causal write order mismatch: expected '${expected.node.toolName}', got '$toolName'",
                alignmentEntry = entry
            )
        }

        if (expected.canonicalHash != actualHash) {
            val entry = AlignmentEntry(
                stepIndex = ++stepCounter,
                baselineNodeId = expected.node.nodeId,
                toolOrComponent = toolName,
                mutating = true,
                status = NodeAlignmentStatus.ARGS_DRIFT,
                detail = "Mutating write argument drift on '$toolName' (${expected.node.nodeId}): expected ${expected.canonicalJson}, actual $actualJson",
                expectedCanonicalArgs = expected.canonicalJson,
                actualCanonicalArgs = actualJson
            )
            alignmentLog.add(entry)
            throw TrajectoryDivergenceException(
                kind = DivergenceKind.MUTATING_ARGS_DRIFT,
                message = "[Tier-3 Divergence Trap] Blocked drifted write arguments on '$toolName': expected ${expected.canonicalJson} vs actual $actualJson",
                alignmentEntry = entry
            )
        }

        writeQueue.removeFirst()
        alignmentLog.add(
            AlignmentEntry(
                stepIndex = ++stepCounter,
                baselineNodeId = expected.node.nodeId,
                toolOrComponent = toolName,
                mutating = true,
                status = NodeAlignmentStatus.MATCHED,
                detail = "Verified causal write barrier & canonical arguments (${expected.node.nodeId})",
                expectedCanonicalArgs = expected.canonicalJson,
                actualCanonicalArgs = actualJson
            )
        )
        return expected.node
    }
}
