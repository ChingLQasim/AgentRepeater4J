package io.agentrepeater.engine

import io.agentrepeater.protocol.model.LlmTurnNode
import io.agentrepeater.protocol.model.RagRetrieveNode

enum class MessageRole {
    SYSTEM,
    USER,
    ASSISTANT,
    TOOL
}

data class ChatMessage(
    val role: MessageRole,
    val content: String? = null,
    val toolCallId: String? = null,
    val toolCalls: List<LlmTurnNode.ToolCallRequest> = emptyList()
)

data class ChatCompletionRequest(
    val model: String,
    val systemPrompt: String,
    val messages: List<ChatMessage>,
    val streamed: Boolean = false
)

data class ChatCompletionResult(
    val model: String,
    val assistantText: String? = null,
    val toolCalls: List<LlmTurnNode.ToolCallRequest> = emptyList(),
    val tokenUsage: LlmTurnNode.TokenUsage = LlmTurnNode.TokenUsage(0, 0),
    val streamed: Boolean = false,
    val ttftMs: Long? = null,
    val chunkIntervalsMs: List<Long> = emptyList()
)

fun interface ChatModelPort {
    fun complete(request: ChatCompletionRequest): ChatCompletionResult
}

interface RagRetrieverPort {
    val componentName: String
        get() = "VectorStore"

    fun retrieve(query: String, topK: Int): List<RagRetrieveNode.RagChunk>
}

data class ToolDefinition(
    val name: String,
    val mutating: Boolean = false,
    val handler: (Map<String, Any?>) -> Any?
)

/**
 * Unified gateway consumed by an Agent loop during both live recording and virtualized replay.
 */
interface AgentExecutionGateway {
    fun retrieveContext(query: String, topK: Int = 3): List<RagRetrieveNode.RagChunk>

    fun callChatModel(request: ChatCompletionRequest): ChatCompletionResult

    fun invokeTool(callId: String, toolName: String, args: Map<String, Any?>): Any?
}
