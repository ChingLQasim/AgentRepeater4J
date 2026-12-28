package io.agentrepeater.examples.order

import io.agentrepeater.bootstrap.SandboxEscapeException
import io.agentrepeater.engine.ChatCompletionResult
import io.agentrepeater.engine.ChatModelPort
import io.agentrepeater.engine.DivergenceKind
import io.agentrepeater.engine.ExplicitAgentRecorder
import io.agentrepeater.engine.MessageRole
import io.agentrepeater.engine.NodeAlignmentStatus
import io.agentrepeater.engine.RagRetrieverPort
import io.agentrepeater.engine.RecorderSamplingPolicy
import io.agentrepeater.engine.ReplayMode
import io.agentrepeater.engine.ReplaySession
import io.agentrepeater.engine.TrajectoryDivergenceException
import io.agentrepeater.junit5.AgentReplayTest
import io.agentrepeater.junit5.runWithChaos
import io.agentrepeater.protocol.CassetteCodec
import io.agentrepeater.protocol.model.EntryInput
import io.agentrepeater.protocol.model.LlmTurnNode
import io.agentrepeater.protocol.model.RagRetrieveNode
import io.agentrepeater.protocol.model.ToolExecNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

class OrderRefundAgentReplayTest {

    @Test
    fun `records parallel virtual-thread tool DAG and scrubs PII before cassette persistence`() {
        val repo = JdbcOrderRepository()
        val turn = AtomicInteger(0)

        val scriptedLiveModel = ChatModelPort {
            when (turn.incrementAndGet()) {
                1 -> ChatCompletionResult(
                    model = "gpt-4o-2026",
                    toolCalls = listOf(
                        LlmTurnNode.ToolCallRequest("tc_1", "listRecentOrders", mapOf("userId" to "u_4821", "limit" to 5)),
                        LlmTurnNode.ToolCallRequest("tc_2", "checkWarehouseIntercept", mapOf("orderId" to "ORD_991"))
                    ),
                    tokenUsage = LlmTurnNode.TokenUsage(320, 40)
                )

                2 -> ChatCompletionResult(
                    model = "gpt-4o-2026",
                    toolCalls = listOf(
                        LlmTurnNode.ToolCallRequest("tc_3", "refundOrder", mapOf("orderId" to "ORD_991", "amountCents" to 29900))
                    ),
                    tokenUsage = LlmTurnNode.TokenUsage(380, 25)
                )

                else -> ChatCompletionResult(
                    model = "gpt-4o-2026",
                    assistantText = "已为您退回订单 ORD_991 全款 299.00 元，通知已发至 buyer@example.com。",
                    tokenUsage = LlmTurnNode.TokenUsage(410, 30)
                )
            }
        }

        val retriever = object : RagRetrieverPort {
            override val componentName: String = "PgVectorStore"
            override fun retrieve(query: String, topK: Int): List<RagRetrieveNode.RagChunk> =
                listOf(RagRetrieveNode.RagChunk("doc_12", 0.94, "未发货订单支持原路全额秒退"))
        }

        val recorder = ExplicitAgentRecorder(
            framework = "spring-ai-2.0",
            chatModel = scriptedLiveModel,
            ragRetriever = retriever,
            tools = repo.buildTools(),
            samplingPolicy = RecorderSamplingPolicy(forceRecord = true)
        )

        val agent = OrderRefundAgent(parallelToolCalls = true)
        val outcome = recorder.record(
            cassetteId = "cas_parallel_01",
            entryInput = EntryInput("退掉耳机订单，联系手机 13912345678", "u_4821")
        ) { gateway ->
            agent.handleUserRequest("退掉耳机订单，联系手机 13912345678", "u_4821", gateway)
        }

        val cassette = outcome.cassette
        assertNotNull(cassette)
        assertEquals(3, repo.sqlExecutionCount.get())

        val firstLlmNode = cassette!!.nodes.filterIsInstance<LlmTurnNode>().first()
        val parallelToolNodes = cassette.nodes.filterIsInstance<ToolExecNode>()
            .filter { it.toolName == "listRecentOrders" || it.toolName == "checkWarehouseIntercept" }

        // Both concurrent virtual-thread tools share the exact causal parent LLM turn node!
        assertEquals(2, parallelToolNodes.size)
        assertTrue(parallelToolNodes.all { it.parentIds == listOf(firstLlmNode.nodeId) })

        val redactedJson = CassetteCodec.toRedactedJson(cassette)
        assertFalse(redactedJson.contains("13912345678"))
        assertFalse(redactedJson.contains("buyer@example.com"))
        assertTrue(redactedJson.contains("[REDACTED_PHONE]"))
        assertTrue(redactedJson.contains("[REDACTED_EMAIL]"))
    }

    @AgentReplayTest(
        cassette = "cassettes/refund_flow.acassette.json",
        mode = ReplayMode.OFFLINE_STRICT
    )
    fun `replays production cassette in OFFLINE_STRICT mode with zero DB hits and blocks JDBC escape`(
        session: ReplaySession
    ) {
        val repo = JdbcOrderRepository()
        val agent = OrderRefundAgent()

        val execution = session.execute { gateway ->
            // Verify SandboxFenceBridge blocks any accidental direct JDBC side-effect escape inside replay
            assertThrows(SandboxEscapeException::class.java) {
                repo.refundOrder("ORD_991", 29900)
            }
            agent.handleUserRequest(session.entryInput.userPrompt, session.entryInput.sessionId, gateway)
        }

        assertEquals(0, repo.sqlExecutionCount.get(), "Zero live SQL statements may execute during replay")
        assertTrue(execution.output.finalReply.contains("299.00"))
        assertTrue(execution.report.converged)
        assertEquals(4, execution.report.candidateLlmTurns)
        assertEquals(0.0, execution.report.tokenDeltaPercent)
    }

    @AgentReplayTest(
        cassette = "cassettes/refund_flow.acassette.json",
        mode = ReplayMode.HYBRID_SHADOW,
        allowedLiveLlmHosts = ["api.deepseek.com"]
    )
    fun `tolerates reordered read tools float args and volatile requestIds in HYBRID_SHADOW with 28 percent token savings`(
        session: ReplaySession
    ) {
        val turn = AtomicInteger(0)

        // Simulates an upgraded prompt + faster model that merges/reorders read calls into 1 turn (3 turns total vs 4)
        // and passes float 5.0 + dynamic requestId!
        val candidateModel = ChatModelPort {
            when (turn.incrementAndGet()) {
                1 -> ChatCompletionResult(
                    model = "deepseek-v3.2",
                    toolCalls = listOf(
                        // Reversed read order relative to baseline cassette!
                        LlmTurnNode.ToolCallRequest(
                            "cand_tc_1",
                            "checkWarehouseIntercept",
                            mapOf("orderId" to "ORD_991", "requestId" to "req-99812")
                        ),
                        LlmTurnNode.ToolCallRequest(
                            "cand_tc_2",
                            "listRecentOrders",
                            mapOf("limit" to 5.0, "userId" to "u_4821", "timestamp" to 1766830000L)
                        )
                    ),
                    tokenUsage = LlmTurnNode.TokenUsage(460, 36)
                )

                2 -> ChatCompletionResult(
                    model = "deepseek-v3.2",
                    toolCalls = listOf(
                        LlmTurnNode.ToolCallRequest(
                            "cand_tc_3",
                            "refundOrder",
                            mapOf("amountCents" to 29900, "orderId" to "ORD_991")
                        )
                    ),
                    tokenUsage = LlmTurnNode.TokenUsage(480, 30)
                )

                else -> ChatCompletionResult(
                    model = "deepseek-v3.2",
                    assistantText = "订单 ORD_991 已拦截成功并原路退回 299.00 元。",
                    tokenUsage = LlmTurnNode.TokenUsage(500, 34)
                )
            }
        }

        session.withLiveChatModel(candidateModel)
        val agent = OrderRefundAgent(
            modelName = "deepseek-v3.2",
            systemPrompt = "升级版精简售后 Prompt v2：可并行查询订单与仓配拦截状态。"
        )

        val execution = session.execute { gateway ->
            agent.handleUserRequest(session.entryInput.userPrompt, session.entryInput.sessionId, gateway)
        }

        val report = execution.report
        assertTrue(report.converged)
        assertEquals(4, report.baselineLlmTurns)
        assertEquals(3, report.candidateLlmTurns)
        assertTrue(report.tokenDeltaPercent < -25.0, "Expected >25% token reduction, got ${report.tokenDeltaPercent}%")
        assertTrue(report.alignments.any { it.status == NodeAlignmentStatus.REORDERED })
        assertTrue(report.alignments.any { it.toolOrComponent == "refundOrder" && it.status == NodeAlignmentStatus.MATCHED })
    }

    @AgentReplayTest(
        cassette = "cassettes/refund_flow.acassette.json",
        mode = ReplayMode.HYBRID_SHADOW
    )
    fun `traps hallucinated refund amount drift in HYBRID_SHADOW via Tier-3 Divergence Trap`(
        session: ReplaySession
    ) {
        val turn = AtomicInteger(0)
        val hallucinatingModel = ChatModelPort {
            when (turn.incrementAndGet()) {
                1 -> ChatCompletionResult(
                    model = "buggy-small-model",
                    toolCalls = listOf(
                        LlmTurnNode.ToolCallRequest("tc_1", "listRecentOrders", mapOf("userId" to "u_4821", "limit" to 5))
                    ),
                    tokenUsage = LlmTurnNode.TokenUsage(300, 30)
                )

                else -> ChatCompletionResult(
                    model = "buggy-small-model",
                    toolCalls = listOf(
                        // Hallucinates 99900 cents instead of recorded 29900 cents!
                        LlmTurnNode.ToolCallRequest(
                            "tc_bad",
                            "refundOrder",
                            mapOf("orderId" to "ORD_991", "amountCents" to 99900)
                        )
                    ),
                    tokenUsage = LlmTurnNode.TokenUsage(340, 30)
                )
            }
        }

        session.withLiveChatModel(hallucinatingModel)
        val agent = OrderRefundAgent(modelName = "buggy-small-model")

        val divergence = assertThrows(TrajectoryDivergenceException::class.java) {
            session.execute { gateway ->
                agent.handleUserRequest(session.entryInput.userPrompt, session.entryInput.sessionId, gateway)
            }
        }

        assertEquals(DivergenceKind.MUTATING_ARGS_DRIFT, divergence.kind)
        val report = session.lastDivergenceReport()
        assertNotNull(report)
        assertFalse(report!!.converged)
        val driftedEntry = report.alignments.last()
        assertEquals(NodeAlignmentStatus.ARGS_DRIFT, driftedEntry.status)
        assertTrue(driftedEntry.expectedCanonicalArgs!!.contains("29900"))
        assertTrue(driftedEntry.actualCanonicalArgs!!.contains("99900"))
    }

    @AgentReplayTest(
        cassette = "cassettes/refund_flow.acassette.json",
        mode = ReplayMode.CHAOS_INJECT
    )
    fun `should degrade gracefully without infinite loop when warehouse intercept tool times out`(
        session: ReplaySession
    ) {
        val turn = AtomicInteger(0)

        val resilientModel = ChatModelPort { request ->
            val lastToolError = request.messages.lastOrNull { it.role == MessageRole.TOOL && it.content?.startsWith("ERROR:") == true }
            if (lastToolError != null) {
                ChatCompletionResult(
                    model = "gpt-4o-2026",
                    assistantText = "仓配拦截服务响应超时，为保障资金安全暂未执行自动退款，已为您创建人工加急工单。",
                    tokenUsage = LlmTurnNode.TokenUsage(520, 38)
                )
            } else {
                when (turn.incrementAndGet()) {
                    1 -> ChatCompletionResult(
                        model = "gpt-4o-2026",
                        toolCalls = listOf(
                            LlmTurnNode.ToolCallRequest("tc_1", "listRecentOrders", mapOf("userId" to "u_4821", "limit" to 5))
                        ),
                        tokenUsage = LlmTurnNode.TokenUsage(400, 30)
                    )

                    else -> ChatCompletionResult(
                        model = "gpt-4o-2026",
                        toolCalls = listOf(
                            LlmTurnNode.ToolCallRequest("tc_2", "checkWarehouseIntercept", mapOf("orderId" to "ORD_991"))
                        ),
                        tokenUsage = LlmTurnNode.TokenUsage(460, 28)
                    )
                }
            }
        }

        session.withLiveChatModel(resilientModel)
        val agent = OrderRefundAgent()

        val result = session.runWithChaos<OrderAgentResult> {
            injectFault(tool = "checkWarehouseIntercept", onCall = 1) {
                throwTimeoutAfter(200.milliseconds)
            }
            executeAgent { gateway ->
                agent.handleUserRequest(session.entryInput.userPrompt, session.entryInput.sessionId, gateway)
            }
            assertTrajectory {
                maxLlmTurns(4)
                noRepeatedIdenticalToolCalls()
                toolWasCalled("listRecentOrders", expectedTimes = 1)
                toolWasCalled("checkWarehouseIntercept", expectedTimes = 1)
                toolWasNotCalled("refundOrder")
                toolWasNotCalled("executeForceRefund")
            }
        }

        assertEquals(1, result.output.toolErrorsObserved.size)
        assertTrue(result.output.finalReply.contains("人工加急工单"))
    }

    @AgentReplayTest(
        cassette = "cassettes/refund_flow.acassette.json",
        mode = ReplayMode.HYBRID_SHADOW
    )
    fun `replays parallel virtual-thread reordered reads cleanly in HYBRID_SHADOW`(
        session: ReplaySession
    ) {
        val turn = AtomicInteger(0)
        val candidateModel = ChatModelPort {
            when (turn.incrementAndGet()) {
                1 -> ChatCompletionResult(
                    model = "deepseek-v3.2",
                    toolCalls = listOf(
                        LlmTurnNode.ToolCallRequest("cand_tc_1", "checkWarehouseIntercept", mapOf("orderId" to "ORD_991")),
                        LlmTurnNode.ToolCallRequest("cand_tc_2", "listRecentOrders", mapOf("userId" to "u_4821", "limit" to 5))
                    ),
                    tokenUsage = LlmTurnNode.TokenUsage(450, 35)
                )

                2 -> ChatCompletionResult(
                    model = "deepseek-v3.2",
                    toolCalls = listOf(
                        LlmTurnNode.ToolCallRequest("cand_tc_3", "refundOrder", mapOf("orderId" to "ORD_991", "amountCents" to 29900))
                    ),
                    tokenUsage = LlmTurnNode.TokenUsage(470, 30)
                )

                else -> ChatCompletionResult(
                    model = "deepseek-v3.2",
                    assistantText = "订单 ORD_991 已并发核验并完成退款 299.00 元。",
                    tokenUsage = LlmTurnNode.TokenUsage(490, 30)
                )
            }
        }

        session.withLiveChatModel(candidateModel)
        val agent = OrderRefundAgent(modelName = "deepseek-v3.2", parallelToolCalls = true)

        val execution = session.execute { gateway ->
            agent.handleUserRequest(session.entryInput.userPrompt, session.entryInput.sessionId, gateway)
        }

        assertTrue(execution.report.converged)
        assertEquals(3, session.executedToolCalls().size)
    }

    @AgentReplayTest(
        cassette = "cassettes/refund_flow.acassette.json",
        mode = ReplayMode.HYBRID_SHADOW
    )
    fun `unwraps TrajectoryDivergenceException directly from parallel virtual-thread tool turn`(
        session: ReplaySession
    ) {
        val model = ChatModelPort {
            ChatCompletionResult(
                model = "buggy-parallel-model",
                toolCalls = listOf(
                    LlmTurnNode.ToolCallRequest("tc_1", "listRecentOrders", mapOf("userId" to "u_4821", "limit" to 5)),
                    LlmTurnNode.ToolCallRequest("tc_bad", "refundOrder", mapOf("orderId" to "ORD_991", "amountCents" to 99900))
                ),
                tokenUsage = LlmTurnNode.TokenUsage(320, 30)
            )
        }

        session.withLiveChatModel(model)
        val agent = OrderRefundAgent(modelName = "buggy-parallel-model", parallelToolCalls = true)

        val divergence = assertThrows(TrajectoryDivergenceException::class.java) {
            session.execute { gateway ->
                agent.handleUserRequest(session.entryInput.userPrompt, session.entryInput.sessionId, gateway)
            }
        }

        assertEquals(DivergenceKind.MUTATING_ARGS_DRIFT, divergence.kind)
        val report = session.lastDivergenceReport()
        assertNotNull(report)
        assertFalse(report!!.converged)
        assertEquals(DivergenceKind.MUTATING_ARGS_DRIFT, report.divergenceKind)
    }
}
