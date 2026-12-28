package io.agentrepeater.engine

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.agentrepeater.bootstrap.SandboxFenceBridge
import io.agentrepeater.protocol.CassetteCodec
import io.agentrepeater.protocol.canonical.CanonicalJsonHasher
import io.agentrepeater.protocol.model.AgentCassette
import io.agentrepeater.protocol.model.EntryInput
import io.agentrepeater.protocol.model.LlmTurnNode
import io.agentrepeater.protocol.model.RagRetrieveNode
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.round

/**
 * World-state virtualized replay session supporting [ReplayMode.OFFLINE_STRICT],
 * [ReplayMode.HYBRID_SHADOW], and [ReplayMode.CHAOS_INJECT].
 */
class ReplaySession(
    val cassette: AgentCassette,
    val config: ReplayConfig = ReplayConfig()
) {
    private val mapper: ObjectMapper = CassetteCodec.mapper().copy().registerKotlinModule()

    private val recordedRagNodes: List<RagRetrieveNode> =
        cassette.nodes.filterIsInstance<RagRetrieveNode>()
    private val recordedLlmNodes: List<LlmTurnNode> =
        cassette.nodes.filterIsInstance<LlmTurnNode>()

    private val configLock = Any()
    private var liveChatModel: ChatModelPort? = null
    private val toolMutatingOverrides = mutableMapOf<String, Boolean>()
    private val chaosRules = mutableListOf<ChaosFaultRule>()

    private val executing = AtomicBoolean(false)
    @Volatile
    private var lastReport: TrajectoryDivergenceReport? = null
    private val executedToolCalls = CopyOnWriteArrayList<ExecutedToolCallRecord>()
    private val candidateLlmTurns = AtomicInteger(0)
    private val candidateTotalTokens = AtomicInteger(0)

    val entryInput: EntryInput
        get() = cassette.entryInput

    fun withLiveChatModel(chatModel: ChatModelPort): ReplaySession {
        synchronized(configLock) {
            this.liveChatModel = chatModel
        }
        return this
    }

    fun registerToolMetadata(toolName: String, mutating: Boolean): ReplaySession {
        synchronized(configLock) {
            this.toolMutatingOverrides[toolName] = mutating
        }
        return this
    }

    fun addChaosRule(rule: ChaosFaultRule): ReplaySession {
        synchronized(configLock) {
            this.chaosRules.add(rule)
        }
        return this
    }

    fun clearChaosRules(): ReplaySession {
        synchronized(configLock) {
            this.chaosRules.clear()
        }
        return this
    }

    fun executedToolCalls(): List<ExecutedToolCallRecord> = executedToolCalls.toList()

    fun candidateLlmTurnCount(): Int = candidateLlmTurns.get()

    fun lastDivergenceReport(): TrajectoryDivergenceReport? = lastReport

    /**
     * Executes [agentRunner] inside an armed [SandboxFenceBridge] with virtualized world state,
     * producing a [TrajectoryDivergenceReport] and throwing [TrajectoryDivergenceException] on non-convergence.
     */
    fun <T> execute(agentRunner: (AgentExecutionGateway) -> T): ReplayExecutionResult<T> {
        return execute(emptyList(), agentRunner)
    }

    /**
     * Executes [agentRunner] with additional [scopedChaosRules] that apply strictly to this invocation
     * and never mutate persistent session configuration.
     */
    fun <T> execute(
        scopedChaosRules: List<ChaosFaultRule>,
        agentRunner: (AgentExecutionGateway) -> T
    ): ReplayExecutionResult<T> {
        if (!executing.compareAndSet(false, true)) {
            throw IllegalStateException(
                "ReplaySession for cassette '${cassette.cassetteId}' is already executing; concurrent or reentrant execute() is not supported"
            )
        }

        try {
            executedToolCalls.clear()
            candidateLlmTurns.set(0)
            candidateTotalTokens.set(0)
            lastReport = null

            val (liveModelSnapshot, overridesSnapshot, activeChaosRules) = synchronized(configLock) {
                Triple(
                    liveChatModel,
                    toolMutatingOverrides.toMap(),
                    chaosRules.toList() + scopedChaosRules
                )
            }

            val effectiveConfig = if (activeChaosRules.isNotEmpty()) {
                // Under chaos fault injection, allow graceful degradation without forcing downstream writes.
                config.copy(
                    mode = ReplayMode.CHAOS_INJECT,
                    enforceAllRecordedWritesCompleted = false
                )
            } else {
                config
            }

            val matcher = SemanticToolMatcher(cassette, effectiveConfig, overridesSnapshot)
            val ragCursor = AtomicInteger(0)
            val llmCursor = AtomicInteger(0)
            val perToolCallCounter = ConcurrentHashMap<String, AtomicInteger>()

            val allowedHosts = if (effectiveConfig.mode == ReplayMode.OFFLINE_STRICT) {
                emptySet()
            } else {
                effectiveConfig.allowedLiveLlmHosts
            }

            val gateway = object : AgentExecutionGateway {
                override fun retrieveContext(query: String, topK: Int): List<RagRetrieveNode.RagChunk> {
                    val exact = recordedRagNodes.firstOrNull { it.query == query }
                    if (exact != null) {
                        return exact.chunks
                    }
                    val idx = ragCursor.getAndIncrement()
                    return if (idx < recordedRagNodes.size) recordedRagNodes[idx].chunks else emptyList()
                }

                override fun callChatModel(request: ChatCompletionRequest): ChatCompletionResult {
                    return when (effectiveConfig.mode) {
                        ReplayMode.OFFLINE_STRICT -> {
                            val idx = llmCursor.getAndIncrement()
                            if (idx >= recordedLlmNodes.size) {
                                throw TrajectoryDivergenceException(
                                    kind = DivergenceKind.OFFLINE_LLM_TURN_EXHAUSTED,
                                    message = "OFFLINE_STRICT cassette '${cassette.cassetteId}' exhausted recorded LLM turns (${recordedLlmNodes.size})"
                                )
                            }
                            val node = recordedLlmNodes[idx]
                            candidateLlmTurns.incrementAndGet()
                            candidateTotalTokens.addAndGet(node.tokenUsage.total())
                            ChatCompletionResult(
                                model = node.model,
                                assistantText = node.assistantText,
                                toolCalls = node.toolCallsRequested,
                                tokenUsage = node.tokenUsage,
                                streamed = node.streamed,
                                ttftMs = node.ttftMs,
                                chunkIntervalsMs = node.chunkIntervalsMs
                            )
                        }

                        ReplayMode.HYBRID_SHADOW, ReplayMode.CHAOS_INJECT -> {
                            val model = liveModelSnapshot ?: throw IllegalStateException(
                                "ReplayMode.${effectiveConfig.mode} requires a live/candidate ChatModelPort via session.withLiveChatModel(...)"
                            )
                            val result = model.complete(request)
                            candidateLlmTurns.incrementAndGet()
                            candidateTotalTokens.addAndGet(result.tokenUsage.total())
                            result
                        }
                    }
                }

                override fun invokeTool(callId: String, toolName: String, args: Map<String, Any?>): Any? {
                    val callOrdinal = perToolCallCounter.computeIfAbsent(toolName) { AtomicInteger(0) }.incrementAndGet()
                    val canonicalJson = CanonicalJsonHasher.canonicalize(args, effectiveConfig.volatileArgKeys)
                    val canonicalHash = CanonicalJsonHasher.sha256Prefixed(canonicalJson)
                    val isMutating = matcher.isMutating(toolName)

                    val matchingChaos = activeChaosRules.firstOrNull { it.toolName == toolName && it.onCall == callOrdinal }
                    if (matchingChaos != null) {
                        when (val action = matchingChaos.action) {
                            is ChaosAction.ThrowException -> {
                                executedToolCalls.add(
                                    ExecutedToolCallRecord(callId, toolName, isMutating, canonicalHash, canonicalJson, failedWithChaosFault = true)
                                )
                                matcher.recordChaosFault(toolName, args, isMutating, action.description)
                                throw action.exceptionFactory()
                            }

                            is ChaosAction.ReturnOverride -> {
                                executedToolCalls.add(
                                    ExecutedToolCallRecord(callId, toolName, isMutating, canonicalHash, canonicalJson, failedWithChaosFault = true)
                                )
                                matcher.recordChaosFault(toolName, args, isMutating, action.description)
                                return action.payload
                            }
                        }
                    }

                    val matchedNode = matcher.matchAndVirtualize(toolName, args)
                    executedToolCalls.add(
                        ExecutedToolCallRecord(callId, toolName, isMutating, canonicalHash, canonicalJson)
                    )

                    if (matchedNode.failed()) {
                        throw ReplayRecordedToolException(
                            matchedNode.toolName,
                            matchedNode.errorType ?: "RecordedToolError",
                            matchedNode.errorMessage ?: "Recorded tool execution failed"
                        )
                    }
                    return matchedNode.result
                }
            }

            var output: T? = null
            var divergenceError: TrajectoryDivergenceException? = null
            var unexpectedError: Throwable? = null

            SandboxFenceBridge.arm(cassette.cassetteId, allowedHosts).use {
                try {
                    output = agentRunner(gateway)
                    val missingKind = matcher.verifyRemainingWrites()
                    if (missingKind != null) {
                        divergenceError = TrajectoryDivergenceException(
                            kind = missingKind,
                            message = "[Tier-3 Divergence Trap] Candidate run finished without executing all expected mutating writes"
                        )
                    }
                } catch (ex: Throwable) {
                    val unwrappedDivergence = findWrappedDivergence(ex)
                    if (unwrappedDivergence != null) {
                        divergenceError = unwrappedDivergence
                    } else {
                        unexpectedError = ex
                    }
                }
            }

            val finalTurns = candidateLlmTurns.get()
            val finalTokens = candidateTotalTokens.get()
            val baselineTokens = cassette.totalInputTokens() + cassette.totalOutputTokens()
            val deltaPct = if (baselineTokens == 0) {
                0.0
            } else {
                round(((finalTokens - baselineTokens).toDouble() / baselineTokens.toDouble()) * 10000.0) / 100.0
            }

            val report = TrajectoryDivergenceReport(
                cassetteId = cassette.cassetteId,
                mode = effectiveConfig.mode,
                converged = divergenceError == null && unexpectedError == null,
                baselineLlmTurns = recordedLlmNodes.size,
                candidateLlmTurns = finalTurns,
                baselineTotalTokens = baselineTokens,
                candidateTotalTokens = finalTokens,
                tokenDeltaPercent = deltaPct,
                alignments = matcher.alignments(),
                divergenceKind = divergenceError?.kind,
                divergenceSummary = divergenceError?.message
                    ?: unexpectedError?.let { "${it.javaClass.simpleName}: ${it.message ?: "Execution failed"}" }
            )
            this.lastReport = report

            if (divergenceError != null) {
                throw divergenceError!!
            }
            if (unexpectedError != null) {
                throw unexpectedError!!
            }

            @Suppress("UNCHECKED_CAST")
            return ReplayExecutionResult(output as T, report)
        } finally {
            executing.set(false)
        }
    }

    private fun findWrappedDivergence(ex: Throwable): TrajectoryDivergenceException? {
        var current: Throwable? = ex
        var depth = 0
        while (current != null && depth < 16) {
            if (current is TrajectoryDivergenceException) {
                return current
            }
            current = if (current is ExecutionException || current is CompletionException) {
                current.cause
            } else {
                null
            }
            depth++
        }
        return null
    }

    inline fun <reified R> convertToolResult(raw: Any?): R {
        return convertValue(raw, R::class.java)
    }

    fun <R> convertValue(raw: Any?, targetType: Class<R>): R {
        return mapper.convertValue(raw, targetType)
    }
}

data class ReplayExecutionResult<T>(
    val output: T,
    val report: TrajectoryDivergenceReport
)

class ReplayRecordedToolException(
    val toolName: String,
    val recordedErrorType: String,
    override val message: String
) : RuntimeException("[$recordedErrorType] $message")
