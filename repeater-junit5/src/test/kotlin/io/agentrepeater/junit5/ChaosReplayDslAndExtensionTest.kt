package io.agentrepeater.junit5

import io.agentrepeater.engine.ChatCompletionRequest
import io.agentrepeater.engine.ChatCompletionResult
import io.agentrepeater.engine.DivergenceKind
import io.agentrepeater.engine.ReplayMode
import io.agentrepeater.engine.ReplaySession
import io.agentrepeater.engine.TrajectoryDivergenceException
import io.agentrepeater.protocol.model.AgentCassette
import io.agentrepeater.protocol.model.LlmTurnNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class ChaosReplayDslAndExtensionTest {

    @AgentReplayTest(
        cassette = "cassettes/minimal_flow.acassette.json",
        mode = ReplayMode.HYBRID_SHADOW
    )
    fun `injects both session and cassette and scopes chaos rules to single runWithChaos call`(
        session: ReplaySession,
        cassette: AgentCassette
    ) {
        assertEquals("cas_junit5_minimal", cassette.cassetteId())
        assertEquals(cassette.cassetteId(), session.cassette.cassetteId())

        session.withLiveChatModel {
            ChatCompletionResult("gpt-4o", assistantText = "ok", tokenUsage = LlmTurnNode.TokenUsage(80, 10))
        }

        // First run injects timeout on checkStatus and skips commitOrder; should converge under chaos.
        var caughtTimeout = false
        session.runWithChaos<String> {
            injectFault("checkStatus", onCall = 1) {
                throwTimeoutAfter(100.milliseconds)
            }
            executeAgent { gateway ->
                gateway.callChatModel(ChatCompletionRequest("gpt-4o", "sys", emptyList()))
                try {
                    gateway.invokeTool("tc_1", "checkStatus", mapOf("id" to "A1"))
                } catch (_: ChaosInjectedTimeoutException) {
                    caughtTimeout = true
                }
                "DEGRADED"
            }
            assertTrajectory {
                maxLlmTurns(1)
                noRepeatedIdenticalToolCalls()
                toolWasCalled("checkStatus", expectedTimes = 1)
                toolWasNotCalled("commitOrder")
                tokenDeltaAtMost(0.0)
            }
        }
        assertTrue(caughtTimeout)

        // Second run on the SAME session must NOT inherit chaos rules and MUST still enforce write barrier.
        val ex = assertThrows(TrajectoryDivergenceException::class.java) {
            session.execute { gateway ->
                gateway.callChatModel(ChatCompletionRequest("gpt-4o", "sys", emptyList()))
                gateway.invokeTool("tc_1", "checkStatus", mapOf("id" to "A1"))
                "SKIPPED_WRITE"
            }
        }
        assertEquals(DivergenceKind.MISSING_EXPECTED_WRITE, ex.kind)
    }
}
