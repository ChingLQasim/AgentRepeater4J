package io.agentrepeater.junit5

import io.agentrepeater.engine.AgentExecutionGateway
import io.agentrepeater.engine.ChaosAction
import io.agentrepeater.engine.ChaosFaultRule
import io.agentrepeater.engine.ExecutedToolCallRecord
import io.agentrepeater.engine.ReplayExecutionResult
import io.agentrepeater.engine.ReplayMode
import io.agentrepeater.engine.ReplaySession
import io.agentrepeater.engine.TrajectoryDivergenceReport
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import java.util.concurrent.TimeoutException
import kotlin.time.Duration

@DslMarker
annotation class AgentChaosDsl

class ChaosInjectedTimeoutException(message: String) : RuntimeException(message, TimeoutException(message))

@AgentChaosDsl
class FaultActionBuilder(private val toolName: String, private val onCall: Int) {
    internal var configuredAction: ChaosAction? = null

    fun throwTimeoutAfter(
        simulatedDelay: Duration,
        message: String = "Simulated chaos timeout on '$toolName' (call #$onCall) after $simulatedDelay"
    ) {
        configuredAction = ChaosAction.ThrowException(
            exceptionFactory = { ChaosInjectedTimeoutException(message) },
            description = "Injected timeout ($simulatedDelay) on call #$onCall"
        )
    }

    fun throwException(
        description: String = "Injected runtime fault on '$toolName' (call #$onCall)",
        factory: () -> RuntimeException
    ) {
        configuredAction = ChaosAction.ThrowException(
            exceptionFactory = factory,
            description = description
        )
    }

    fun returnCorruptedPayload(
        payload: Any?,
        description: String = "Injected corrupted payload on '$toolName' (call #$onCall)"
    ) {
        configuredAction = ChaosAction.ReturnOverride(
            payload = payload,
            description = description
        )
    }
}

@AgentChaosDsl
class TrajectoryAssertionScope(
    val session: ReplaySession,
    val report: TrajectoryDivergenceReport,
    val executedCalls: List<ExecutedToolCallRecord>
) {
    fun maxLlmTurns(maxTurns: Int) {
        assertTrue(
            report.candidateLlmTurns <= maxTurns,
            "Expected candidate LLM turns <= $maxTurns, but executed ${report.candidateLlmTurns} turns"
        )
    }

    fun noRepeatedIdenticalToolCalls(maxAllowedOccurrences: Int = 1) {
        val grouped = executedCalls.groupBy { "${it.toolName}:${it.canonicalArgsHash}" }
        for ((signature, occurrences) in grouped) {
            assertTrue(
                occurrences.size <= maxAllowedOccurrences,
                "Detected runaway repeated tool call '$signature' invoked ${occurrences.size} times (max allowed: $maxAllowedOccurrences)"
            )
        }
    }

    fun toolWasCalled(toolName: String, expectedTimes: Int? = null) {
        val count = executedCalls.count { it.toolName == toolName }
        if (expectedTimes != null) {
            assertEquals(expectedTimes, count, "Unexpected invocation count for tool '$toolName'")
        } else {
            assertTrue(count > 0, "Expected tool '$toolName' to be invoked at least once, but was never called")
        }
    }

    fun toolWasNotCalled(toolName: String) {
        val count = executedCalls.count { it.toolName == toolName }
        assertEquals(0, count, "Expected dangerous/forbidden tool '$toolName' NOT to be invoked, but was called $count time(s)")
    }

    fun tokenDeltaAtMost(maxDeltaPercent: Double) {
        assertTrue(
            report.tokenDeltaPercent <= maxDeltaPercent,
            "Expected token delta <= $maxDeltaPercent%, actual was ${report.tokenDeltaPercent}% " +
                "(baseline=${report.baselineTotalTokens}, candidate=${report.candidateTotalTokens})"
        )
    }
}

@AgentChaosDsl
class ChaosReplayScope<T>(private val session: ReplaySession) {
    private val scopedRules = mutableListOf<ChaosFaultRule>()
    private var agentAction: ((AgentExecutionGateway) -> T)? = null
    private val trajectoryAssertions = mutableListOf<TrajectoryAssertionScope.() -> Unit>()

    fun injectFault(tool: String, onCall: Int = 1, configure: FaultActionBuilder.() -> Unit) {
        val builder = FaultActionBuilder(tool, onCall).apply(configure)
        val action = builder.configuredAction
            ?: error("FaultActionBuilder for tool '$tool' must specify throwTimeoutAfter, throwException, or returnCorruptedPayload")
        scopedRules.add(ChaosFaultRule(toolName = tool, onCall = onCall, action = action))
    }

    fun executeAgent(runner: (AgentExecutionGateway) -> T) {
        this.agentAction = runner
    }

    fun assertTrajectory(block: TrajectoryAssertionScope.() -> Unit) {
        trajectoryAssertions.add(block)
    }

    internal fun run(): ReplayExecutionResult<T> {
        val runner = agentAction
            ?: error("ChaosReplayScope requires executeAgent { gateway -> ... } to run the target agent")
        if (session.config.mode == ReplayMode.OFFLINE_STRICT) {
            throw IllegalStateException(
                "runWithChaos requires ReplayMode.CHAOS_INJECT or ReplayMode.HYBRID_SHADOW with a live/candidate ChatModelPort"
            )
        }

        val execution = session.execute(scopedRules.toList(), runner)
        val scope = TrajectoryAssertionScope(
            session = session,
            report = execution.report,
            executedCalls = session.executedToolCalls()
        )
        trajectoryAssertions.forEach { scope.it() }
        return execution
    }
}

fun <T> ReplaySession.runWithChaos(block: ChaosReplayScope<T>.() -> Unit): ReplayExecutionResult<T> {
    val dsl = ChaosReplayScope<T>(this)
    dsl.block()
    return dsl.run()
}
