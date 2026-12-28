package io.agentrepeater.engine

import io.agentrepeater.protocol.model.AgentCassette
import io.agentrepeater.protocol.model.EntryInput
import io.agentrepeater.protocol.model.LlmTurnNode
import io.agentrepeater.protocol.model.RagRetrieveNode
import io.agentrepeater.protocol.model.SamplingReason
import io.agentrepeater.protocol.model.ToolExecNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.SocketTimeoutException
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ReplaySessionAndRecorderTest {

    private fun sampleCassette(): AgentCassette = AgentCassette(
        AgentCassette.CURRENT_SCHEMA_VERSION,
        "cas_session_test",
        Instant.parse("2026-12-27T08:00:00Z"),
        "test-framework",
        SamplingReason.FORCED,
        EntryInput("refund order", "sess_01"),
        listOf(
            LlmTurnNode(
                "n1", emptyList(), "gpt-4o", "sha256:p", false, null, "ok",
                emptyList(), LlmTurnNode.TokenUsage(100, 20), 10L
            ),
            ToolExecNode(
                "n2", listOf("n1"), "tc_read", "listRecentOrders", false,
                mapOf("userId" to "u_1"), "sha256:auto", listOf(mapOf("orderId" to "ORD_1")),
                null, null, 5L
            ),
            ToolExecNode(
                "n3", listOf("n1"), "tc_write", "refundOrder", true,
                mapOf("orderId" to "ORD_1", "amountCents" to 29900), "sha256:auto",
                mapOf("status" to "SUCCESS"), null, null, 9L
            )
        ),
        emptyMap()
    )

    @Test
    fun handlesConcurrentVirtualThreadToolCallsAndChatModelTurnsSafely() {
        val cassette = sampleCassette()
        val session = ReplaySession(cassette, ReplayConfig(mode = ReplayMode.HYBRID_SHADOW, allowIdempotentReadReuse = true))
        session.withLiveChatModel {
            ChatCompletionResult("candidate", assistantText = "ok", tokenUsage = LlmTurnNode.TokenUsage(10, 5))
        }

        val toolThreads = 64
        val llmThreads = 32
        val execution = session.execute { gateway ->
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                val startLatch = CountDownLatch(1)
                val toolFutures = (1..toolThreads).map { i ->
                    executor.submit {
                        startLatch.await()
                        gateway.invokeTool("tc_$i", "listRecentOrders", mapOf("userId" to "u_1"))
                    }
                }
                val llmFutures = (1..llmThreads).map {
                    executor.submit {
                        startLatch.await()
                        gateway.callChatModel(ChatCompletionRequest("candidate", "sys", emptyList()))
                    }
                }
                startLatch.countDown()
                toolFutures.forEach { it.get() }
                llmFutures.forEach { it.get() }
            }
            gateway.invokeTool("tc_write", "refundOrder", mapOf("orderId" to "ORD_1", "amountCents" to 29900))
            "DONE"
        }

        assertEquals("DONE", execution.output)
        assertEquals(toolThreads + 1, session.executedToolCalls().size)
        assertEquals(llmThreads, session.candidateLlmTurnCount())
        assertEquals(llmThreads * 15, execution.report.candidateTotalTokens)
    }

    @Test
    fun unwrapsExecutionExceptionAndCompletionExceptionWrappingDivergenceException() {
        val session = ReplaySession(sampleCassette(), ReplayConfig(mode = ReplayMode.HYBRID_SHADOW))

        val fromExec = assertThrows(TrajectoryDivergenceException::class.java) {
            session.execute {
                throw ExecutionException(
                    TrajectoryDivergenceException(DivergenceKind.MUTATING_ARGS_DRIFT, "drifted inside executor")
                )
            }
        }
        assertEquals(DivergenceKind.MUTATING_ARGS_DRIFT, fromExec.kind)
        assertEquals(false, session.lastDivergenceReport()?.converged)
        assertEquals(DivergenceKind.MUTATING_ARGS_DRIFT, session.lastDivergenceReport()?.divergenceKind)

        val fromCompletion = assertThrows(TrajectoryDivergenceException::class.java) {
            session.execute {
                throw CompletionException(
                    TrajectoryDivergenceException(DivergenceKind.UNEXPECTED_MUTATING_TOOL, "drifted inside cf")
                )
            }
        }
        assertEquals(DivergenceKind.UNEXPECTED_MUTATING_TOOL, fromCompletion.kind)
        assertEquals(DivergenceKind.UNEXPECTED_MUTATING_TOOL, session.lastDivergenceReport()?.divergenceKind)
    }

    @Test
    fun replacesStaleLastReportWhenNonDivergenceExceptionEscapesExecute() {
        val session = ReplaySession(sampleCassette(), ReplayConfig(mode = ReplayMode.OFFLINE_STRICT))

        val ok = session.execute { gateway ->
            gateway.callChatModel(ChatCompletionRequest("gpt-4o", "sys", emptyList()))
            gateway.invokeTool("tc_w", "refundOrder", mapOf("orderId" to "ORD_1", "amountCents" to 29900))
            "OK"
        }
        assertTrue(ok.report.converged)
        assertTrue(session.lastDivergenceReport()!!.converged)

        val boom = IllegalStateException("live LLM 503")
        val thrown = assertThrows(IllegalStateException::class.java) {
            session.execute { throw boom }
        }
        assertSame(boom, thrown)

        val reportAfterFailure = session.lastDivergenceReport()
        assertNotNull(reportAfterFailure)
        assertFalse(reportAfterFailure!!.converged)
        assertNull(reportAfterFailure.divergenceKind)
        assertTrue(reportAfterFailure.divergenceSummary?.contains("live LLM 503") == true)
    }

    @Test
    fun rejectsConcurrentReentrantExecuteOnSameSession() {
        val session = ReplaySession(sampleCassette(), ReplayConfig(mode = ReplayMode.OFFLINE_STRICT))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)

        val first = CompletableFuture.supplyAsync {
            session.execute { gateway ->
                entered.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS))
                gateway.invokeTool("tc_w", "refundOrder", mapOf("orderId" to "ORD_1", "amountCents" to 29900))
                "FIRST_OK"
            }
        }

        assertTrue(entered.await(5, TimeUnit.SECONDS))
        try {
            assertThrows(IllegalStateException::class.java) {
                session.execute { "SECOND" }
            }
        } finally {
            release.countDown()
        }
        assertEquals("FIRST_OK", first.get(5, TimeUnit.SECONDS).output)
    }

    @Test
    fun recordsMutatingFlagConsistentlyAcrossChaosAndOverridePaths() {
        val session = ReplaySession(sampleCassette(), ReplayConfig(mode = ReplayMode.CHAOS_INJECT))
        session.withLiveChatModel {
            ChatCompletionResult("gpt-4o", assistantText = "degraded", tokenUsage = LlmTurnNode.TokenUsage(10, 5))
        }
        session.addChaosRule(
            ChaosFaultRule(
                toolName = "refundOrder",
                onCall = 1,
                action = ChaosAction.ThrowException({ RuntimeException("gateway down") }, "Injected gateway failure")
            )
        )
        // Override listRecentOrders to mutating=true to verify normal matched path records effective flag
        session.registerToolMetadata("listRecentOrders", mutating = true)

        val exec = session.execute { gateway ->
            try {
                gateway.invokeTool("tc_w", "refundOrder", mapOf("orderId" to "ORD_1", "amountCents" to 29900))
            } catch (_: RuntimeException) {
            }
            gateway.invokeTool("tc_r", "listRecentOrders", mapOf("userId" to "u_1"))
            "DEGRADED"
        }

        val calls = session.executedToolCalls()
        val chaosRecord = calls.first { it.toolName == "refundOrder" }
        val chaosAlignment = exec.report.alignments.first { it.toolOrComponent == "refundOrder" }
        assertTrue(chaosRecord.mutating, "Chaos record on recorded mutating tool must have mutating=true")
        assertTrue(chaosAlignment.mutating, "Chaos alignment on recorded mutating tool must have mutating=true")

        val overrideRecord = calls.first { it.toolName == "listRecentOrders" }
        val overrideAlignment = exec.report.alignments.first { it.toolOrComponent == "listRecentOrders" }
        assertTrue(overrideRecord.mutating, "ExecutedToolCallRecord must reflect toolMutatingOverrides")
        assertTrue(overrideAlignment.mutating, "AlignmentEntry must reflect toolMutatingOverrides")
    }

    @Test
    fun recorderRetainsTimeoutLlmRagAndToolFailureSessionsAtZeroBaselineRate() {
        val policy = RecorderSamplingPolicy(forceRecord = false, baselineSampleRate = 0.0)
        val okModel = ChatModelPort {
            ChatCompletionResult("gpt-4o", assistantText = "ok", tokenUsage = LlmTurnNode.TokenUsage(10, 5))
        }
        val okRetriever = object : RagRetrieverPort {
            override val componentName = "Vec"
            override fun retrieve(query: String, topK: Int) = emptyList<RagRetrieveNode.RagChunk>()
        }

        // Clean normal session -> dropped at 0% baseline
        val cleanRecorder = ExplicitAgentRecorder("test", okModel, okRetriever, samplingPolicy = policy)
        val cleanOutcome = cleanRecorder.record("cas_clean", EntryInput("hi", "s_clean")) { gw ->
            gw.retrieveContext("q", 1)
            gw.callChatModel(ChatCompletionRequest("gpt-4o", "sys", emptyList()))
        }
        assertNull(cleanOutcome.error)
        assertNull(cleanOutcome.cassette)

        // LLM timeout -> retained as TIMEOUT
        val timeoutRecorder = ExplicitAgentRecorder(
            "test",
            ChatModelPort { throw RuntimeException("upstream failed", SocketTimeoutException("read timed out")) },
            okRetriever,
            samplingPolicy = policy
        )
        val timeoutOutcome = timeoutRecorder.record("cas_llm_to", EntryInput("hi", "s_to")) { gw ->
            gw.callChatModel(ChatCompletionRequest("gpt-4o", "sys", emptyList()))
        }
        assertNotNull(timeoutOutcome.error)
        assertNotNull(timeoutOutcome.cassette)
        assertEquals(SamplingReason.TIMEOUT, timeoutOutcome.cassette!!.samplingReason())
        assertEquals("llm", timeoutOutcome.cassette!!.metadata()["failureStage"])

        // LLM non-timeout error -> retained with failureStage=llm
        val llmErrRecorder = ExplicitAgentRecorder(
            "test",
            ChatModelPort { throw RuntimeException("HTTP 503") },
            okRetriever,
            samplingPolicy = policy
        )
        val llmErrOutcome = llmErrRecorder.record("cas_llm_err", EntryInput("hi", "s_err")) { gw ->
            gw.callChatModel(ChatCompletionRequest("gpt-4o", "sys", emptyList()))
        }
        assertNotNull(llmErrOutcome.error)
        assertNotNull(llmErrOutcome.cassette)
        assertEquals(SamplingReason.SESSION_ERROR, llmErrOutcome.cassette!!.samplingReason())
        assertEquals("llm", llmErrOutcome.cassette!!.metadata()["failureStage"])

        // RAG error -> retained with failureStage=rag
        val failingRetriever = object : RagRetrieverPort {
            override val componentName = "Vec"
            override fun retrieve(query: String, topK: Int): List<RagRetrieveNode.RagChunk> {
                throw RuntimeException("vector db down")
            }
        }
        val ragErrRecorder = ExplicitAgentRecorder("test", okModel, failingRetriever, samplingPolicy = policy)
        val ragErrOutcome = ragErrRecorder.record("cas_rag_err", EntryInput("hi", "s_rag")) { gw ->
            gw.retrieveContext("q", 1)
        }
        assertNotNull(ragErrOutcome.error)
        assertNotNull(ragErrOutcome.cassette)
        assertEquals(SamplingReason.SESSION_ERROR, ragErrOutcome.cassette!!.samplingReason())
        assertEquals("rag", ragErrOutcome.cassette!!.metadata()["failureStage"])

        // Tool error -> retained as TOOL_ERROR
        val toolErrRecorder = ExplicitAgentRecorder(
            "test",
            okModel,
            okRetriever,
            tools = listOf(ToolDefinition("boom", false) { throw RuntimeException("db err") }),
            samplingPolicy = policy
        )
        val toolErrOutcome = toolErrRecorder.record("cas_tool_err", EntryInput("hi", "s_tool")) { gw ->
            gw.invokeTool("tc_1", "boom", emptyMap())
        }
        assertNotNull(toolErrOutcome.error)
        assertNotNull(toolErrOutcome.cassette)
        assertEquals(SamplingReason.TOOL_ERROR, toolErrOutcome.cassette!!.samplingReason())
    }
}
