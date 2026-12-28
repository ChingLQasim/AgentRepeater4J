package io.agentrepeater.engine

import io.agentrepeater.bootstrap.ExecutionContextBridge
import io.agentrepeater.protocol.canonical.CanonicalJsonHasher
import io.agentrepeater.protocol.model.AgentCassette
import io.agentrepeater.protocol.model.EntryInput
import io.agentrepeater.protocol.model.LlmTurnNode
import io.agentrepeater.protocol.model.RagRetrieveNode
import io.agentrepeater.protocol.model.ToolExecNode
import io.agentrepeater.protocol.sampling.TailSamplingSessionBuffer
import java.net.SocketTimeoutException
import java.net.http.HttpTimeoutException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

data class RecorderSamplingPolicy(
    val maxBufferedNodes: Int = 128,
    val maxConsecutiveToolTurns: Int = 5,
    val baselineSampleRate: Double = 0.01,
    val forceRecord: Boolean = false
)

data class RecordedSessionOutcome<T>(
    val output: T?,
    val error: Throwable?,
    val cassette: AgentCassette?
)

/**
 * Phase 1 zero-bytecode explicit wrapper recorder constructing a Causal Execution DAG
 * via [ExecutionContextBridge] and applying [TailSamplingSessionBuffer].
 */
class ExplicitAgentRecorder(
    private val framework: String,
    private val chatModel: ChatModelPort,
    private val ragRetriever: RagRetrieverPort? = null,
    tools: List<ToolDefinition> = emptyList(),
    private val samplingPolicy: RecorderSamplingPolicy = RecorderSamplingPolicy(forceRecord = true)
) {
    private val toolMap: Map<String, ToolDefinition> = tools.associateBy { it.name }

    fun <T> record(
        cassetteId: String,
        entryInput: EntryInput,
        metadata: Map<String, String> = emptyMap(),
        block: (AgentExecutionGateway) -> T
    ): RecordedSessionOutcome<T> {
        val nodeSeq = AtomicInteger(0)
        val buffer = TailSamplingSessionBuffer(
            cassetteId,
            framework,
            entryInput,
            samplingPolicy.maxBufferedNodes,
            samplingPolicy.maxConsecutiveToolTurns,
            samplingPolicy.baselineSampleRate
        )
        if (samplingPolicy.forceRecord) {
            buffer.markForceFlush()
        }

        val failureMeta = ConcurrentHashMap<String, String>()
        fun recordFailureSignal(stage: String, ex: Throwable) {
            if (isTimeoutException(ex)) {
                buffer.markTimeout()
            } else {
                buffer.markSessionError()
            }
            failureMeta.putIfAbsent("failureStage", stage)
            failureMeta.putIfAbsent("failureErrorType", ex.javaClass.name)
            failureMeta.putIfAbsent("failureErrorMessage", ex.message ?: "")
        }

        val gateway = object : AgentExecutionGateway {
            override fun retrieveContext(query: String, topK: Int): List<RagRetrieveNode.RagChunk> {
                val retriever = ragRetriever ?: return emptyList()
                val nodeId = "n${nodeSeq.incrementAndGet()}"
                val startNs = System.nanoTime()
                val chunks = ExecutionContextBridge.enterNode(nodeId).use { entered ->
                    try {
                        val retrieved = retriever.retrieve(query, topK)
                        val durationMs = (System.nanoTime() - startNs) / 1_000_000
                        buffer.recordNode(
                            RagRetrieveNode(
                                nodeId,
                                entered.parentIds(),
                                retriever.componentName,
                                query,
                                topK,
                                retrieved,
                                durationMs
                            )
                        )
                        retrieved
                    } catch (ex: Throwable) {
                        recordFailureSignal("rag", ex)
                        throw ex
                    }
                }
                ExecutionContextBridge.advanceFrontier(listOf(nodeId))
                return chunks
            }

            override fun callChatModel(request: ChatCompletionRequest): ChatCompletionResult {
                val nodeId = "n${nodeSeq.incrementAndGet()}"
                val startNs = System.nanoTime()
                val response = ExecutionContextBridge.enterNode(nodeId).use { entered ->
                    try {
                        val completed = chatModel.complete(request)
                        val durationMs = (System.nanoTime() - startNs) / 1_000_000
                        buffer.recordNode(
                            LlmTurnNode(
                                nodeId,
                                entered.parentIds(),
                                LlmTurnNode.KIND,
                                completed.model,
                                CanonicalJsonHasher.sha256Prefixed(request.systemPrompt),
                                completed.streamed,
                                completed.ttftMs,
                                completed.chunkIntervalsMs,
                                completed.assistantText,
                                completed.toolCalls,
                                completed.tokenUsage,
                                durationMs
                            )
                        )
                        completed
                    } catch (ex: Throwable) {
                        recordFailureSignal("llm", ex)
                        throw ex
                    }
                }
                ExecutionContextBridge.advanceFrontier(listOf(nodeId))
                return response
            }

            override fun invokeTool(callId: String, toolName: String, args: Map<String, Any?>): Any? {
                val definition = toolMap[toolName]
                    ?: throw IllegalArgumentException("Unregistered tool '$toolName'")
                val nodeId = "n${nodeSeq.incrementAndGet()}"
                val startNs = System.nanoTime()
                val canonicalHash = CanonicalJsonHasher.hash(args)

                ExecutionContextBridge.enterNode(nodeId).use { entered ->
                    try {
                        val result = definition.handler(args)
                        val durationMs = (System.nanoTime() - startNs) / 1_000_000
                        buffer.recordNode(
                            ToolExecNode(
                                nodeId,
                                entered.parentIds(),
                                callId,
                                toolName,
                                definition.mutating,
                                args,
                                canonicalHash,
                                result,
                                null,
                                null,
                                durationMs
                            )
                        )
                        return result
                    } catch (ex: Throwable) {
                        val durationMs = (System.nanoTime() - startNs) / 1_000_000
                        buffer.recordNode(
                            ToolExecNode(
                                nodeId,
                                entered.parentIds(),
                                callId,
                                toolName,
                                definition.mutating,
                                args,
                                canonicalHash,
                                null,
                                ex.javaClass.name,
                                ex.message,
                                durationMs
                            )
                        )
                        throw ex
                    }
                }
            }
        }

        var output: T? = null
        var uncaught: Throwable? = null
        ExecutionContextBridge.startSession(entryInput.sessionId).use {
            try {
                output = block(gateway)
            } catch (ex: Throwable) {
                uncaught = ex
                recordFailureSignal("session", ex)
            }
        }

        val mergedMetadata = LinkedHashMap<String, String>(failureMeta)
        mergedMetadata.putAll(metadata)
        val sealed = buffer.decideAndSeal(mergedMetadata).orElse(null)
        return RecordedSessionOutcome(output, uncaught, sealed)
    }

    private fun isTimeoutException(ex: Throwable): Boolean {
        val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        var current: Throwable? = ex
        while (current != null && visited.add(current)) {
            if (current is TimeoutException ||
                current is SocketTimeoutException ||
                current is HttpTimeoutException ||
                current.javaClass.simpleName.contains("Timeout", ignoreCase = true)
            ) {
                return true
            }
            current = current.cause
        }
        return false
    }
}
