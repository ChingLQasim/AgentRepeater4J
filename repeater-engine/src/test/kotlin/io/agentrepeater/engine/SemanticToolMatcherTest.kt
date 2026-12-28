package io.agentrepeater.engine

import io.agentrepeater.protocol.model.AgentCassette
import io.agentrepeater.protocol.model.EntryInput
import io.agentrepeater.protocol.model.LlmTurnNode
import io.agentrepeater.protocol.model.SamplingReason
import io.agentrepeater.protocol.model.ToolExecNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant

class SemanticToolMatcherTest {

    private fun buildCassette(
        llmNodes: List<LlmTurnNode> = emptyList(),
        toolNodes: List<ToolExecNode> = emptyList()
    ): AgentCassette {
        return AgentCassette(
            AgentCassette.CURRENT_SCHEMA_VERSION,
            "cas_matcher_test",
            Instant.parse("2026-12-27T08:00:00Z"),
            "test-framework",
            SamplingReason.FORCED,
            EntryInput("test prompt", "sess_matcher"),
            llmNodes + toolNodes,
            emptyMap()
        )
    }

    private fun readNode(nodeId: String, toolName: String, args: Map<String, Any?>, result: Any? = mapOf("ok" to true)) =
        ToolExecNode(nodeId, emptyList(), "tc_$nodeId", toolName, false, args, "sha256:auto", result, null, null, 5L)

    private fun writeNode(nodeId: String, toolName: String, args: Map<String, Any?>, result: Any? = mapOf("ok" to true)) =
        ToolExecNode(nodeId, emptyList(), "tc_$nodeId", toolName, true, args, "sha256:auto", result, null, null, 8L)

    @Test
    fun throwsUnrecordedReadToolWhenNoReadSnapshotMatches() {
        val cassette = buildCassette(
            toolNodes = listOf(readNode("n1", "getOrder", mapOf("orderId" to "ORD_1")))
        )
        val matcher = SemanticToolMatcher(cassette, ReplayConfig())

        val ex = assertThrows(TrajectoryDivergenceException::class.java) {
            matcher.matchAndVirtualize("getOrder", mapOf("orderId" to "ORD_2"))
        }
        assertEquals(DivergenceKind.UNRECORDED_READ_TOOL, ex.kind)
        assertEquals(NodeAlignmentStatus.ARGS_DRIFT, matcher.alignments().last().status)
    }

    @Test
    fun enforcesIdempotentReadReuseFlag() {
        val cassette = buildCassette(
            toolNodes = listOf(readNode("n1", "getOrder", mapOf("orderId" to "ORD_1")))
        )
        val matcher = SemanticToolMatcher(cassette, ReplayConfig(allowIdempotentReadReuse = false))

        matcher.matchAndVirtualize("getOrder", mapOf("orderId" to "ORD_1"))

        val ex = assertThrows(TrajectoryDivergenceException::class.java) {
            matcher.matchAndVirtualize("getOrder", mapOf("orderId" to "ORD_1"))
        }
        assertEquals(DivergenceKind.UNRECORDED_READ_TOOL, ex.kind)
    }

    @Test
    fun throwsUnexpectedMutatingToolForExtraWriteOrWrongOrder() {
        val cassette = buildCassette(
            toolNodes = listOf(
                writeNode("n1", "reserveStock", mapOf("sku" to "SKU_1")),
                writeNode("n2", "chargeCard", mapOf("cents" to 100))
            )
        )
        val orderMatcher = SemanticToolMatcher(cassette, ReplayConfig())
        val wrongOrder = assertThrows(TrajectoryDivergenceException::class.java) {
            orderMatcher.matchAndVirtualize("chargeCard", mapOf("cents" to 100))
        }
        assertEquals(DivergenceKind.UNEXPECTED_MUTATING_TOOL, wrongOrder.kind)

        val extraMatcher = SemanticToolMatcher(cassette, ReplayConfig())
        extraMatcher.matchAndVirtualize("reserveStock", mapOf("sku" to "SKU_1"))
        extraMatcher.matchAndVirtualize("chargeCard", mapOf("cents" to 100))
        val extra = assertThrows(TrajectoryDivergenceException::class.java) {
            extraMatcher.matchAndVirtualize("chargeCard", mapOf("cents" to 100))
        }
        assertEquals(DivergenceKind.UNEXPECTED_MUTATING_TOOL, extra.kind)
    }

    @Test
    fun throwsMutatingArgsDriftWhenWriteArgumentsChange() {
        val cassette = buildCassette(
            toolNodes = listOf(writeNode("n1", "refundOrder", mapOf("orderId" to "ORD_1", "amountCents" to 29900)))
        )
        val matcher = SemanticToolMatcher(cassette, ReplayConfig())

        val ex = assertThrows(TrajectoryDivergenceException::class.java) {
            matcher.matchAndVirtualize("refundOrder", mapOf("orderId" to "ORD_1", "amountCents" to 99900))
        }
        assertEquals(DivergenceKind.MUTATING_ARGS_DRIFT, ex.kind)
    }

    @Test
    fun reportsMissingExpectedWriteWhenBarrierNotDrained() {
        val cassette = buildCassette(
            toolNodes = listOf(writeNode("n1", "refundOrder", mapOf("orderId" to "ORD_1")))
        )
        val matcher = SemanticToolMatcher(cassette, ReplayConfig(enforceAllRecordedWritesCompleted = true))

        assertEquals(DivergenceKind.MISSING_EXPECTED_WRITE, matcher.verifyRemainingWrites())
        assertEquals(NodeAlignmentStatus.MISSING_WRITE, matcher.alignments().last().status)
    }

    @Test
    fun throwsOfflineLlmTurnExhaustedWhenSessionExceedsRecordedTurns() {
        val cassette = buildCassette(
            llmNodes = listOf(
                LlmTurnNode(
                    "n1", emptyList(), "gpt-4o", "sha256:p", false, null, "done",
                    emptyList(), LlmTurnNode.TokenUsage(10, 5), 10L
                )
            )
        )
        val session = ReplaySession(cassette, ReplayConfig(mode = ReplayMode.OFFLINE_STRICT))

        val ex = assertThrows(TrajectoryDivergenceException::class.java) {
            session.execute { gateway ->
                gateway.callChatModel(ChatCompletionRequest("gpt-4o", "sys", emptyList()))
                gateway.callChatModel(ChatCompletionRequest("gpt-4o", "sys", emptyList()))
            }
        }
        assertEquals(DivergenceKind.OFFLINE_LLM_TURN_EXHAUSTED, ex.kind)
    }

    @Test
    fun keepsRecordedMutatingToolClassificationAfterQueueConsumedAndAppliesPrefixHeuristic() {
        val cassette = buildCassette(
            toolNodes = listOf(writeNode("n1", "checkAndCharge", mapOf("orderId" to "ORD_1")))
        )
        val matcher = SemanticToolMatcher(cassette, ReplayConfig())

        matcher.matchAndVirtualize("checkAndCharge", mapOf("orderId" to "ORD_1"))

        // Even though the single write has been consumed, checkAndCharge must remain classified as mutating!
        val secondCall = assertThrows(TrajectoryDivergenceException::class.java) {
            matcher.matchAndVirtualize("checkAndCharge", mapOf("orderId" to "ORD_1"))
        }
        assertEquals(DivergenceKind.UNEXPECTED_MUTATING_TOOL, secondCall.kind)

        // Unknown tools follow read-only prefix heuristic
        val unknownRead = assertThrows(TrajectoryDivergenceException::class.java) {
            matcher.matchAndVirtualize("getFoo", emptyMap())
        }
        assertEquals(DivergenceKind.UNRECORDED_READ_TOOL, unknownRead.kind)
        assertFalse(unknownRead.alignmentEntry!!.mutating)

        val unknownWrite = assertThrows(TrajectoryDivergenceException::class.java) {
            matcher.matchAndVirtualize("deleteFoo", emptyMap())
        }
        assertEquals(DivergenceKind.UNEXPECTED_MUTATING_TOOL, unknownWrite.kind)
        assertTrue(unknownWrite.alignmentEntry!!.mutating)
    }
}
