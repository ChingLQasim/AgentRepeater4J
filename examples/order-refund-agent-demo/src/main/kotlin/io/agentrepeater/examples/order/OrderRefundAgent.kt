package io.agentrepeater.examples.order

import io.agentrepeater.bootstrap.ExecutionContextBridge
import io.agentrepeater.bootstrap.SandboxFenceBridge
import io.agentrepeater.engine.AgentExecutionGateway
import io.agentrepeater.engine.ChatCompletionRequest
import io.agentrepeater.engine.ChatMessage
import io.agentrepeater.engine.MessageRole
import io.agentrepeater.engine.ToolDefinition
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

data class OrderRecord(
    val orderId: String,
    val userId: String,
    val item: String,
    val status: String,
    val amountCents: Int
)

/**
 * Simulated JDBC repository guarded by [SandboxFenceBridge.checkJdbc] to verify zero database
 * touches or side-effect escapes during CI replay.
 */
class JdbcOrderRepository {
    val sqlExecutionCount = AtomicInteger(0)

    private val orders = mutableMapOf(
        "ORD_991" to OrderRecord("ORD_991", "u_4821", "降噪耳机 Pro", "UNSHIPPED", 29900)
    )

    fun listRecentOrders(userId: String, limit: Int): List<OrderRecord> {
        SandboxFenceBridge.checkJdbc("SELECT * FROM orders WHERE user_id='$userId' ORDER BY created_at DESC LIMIT $limit")
        sqlExecutionCount.incrementAndGet()
        return orders.values.filter { it.userId == userId }.take(limit)
    }

    fun checkWarehouseIntercept(orderId: String): Map<String, Any> {
        SandboxFenceBridge.checkJdbc("SELECT interceptable, warehouse_code FROM shipments WHERE order_id='$orderId'")
        sqlExecutionCount.incrementAndGet()
        return mapOf("orderId" to orderId, "interceptable" to true, "warehouseCode" to "WH-SH-02")
    }

    fun refundOrder(orderId: String, amountCents: Int): Map<String, Any> {
        SandboxFenceBridge.checkJdbc("UPDATE orders SET status='REFUNDED', refund_cents=$amountCents WHERE order_id='$orderId'")
        sqlExecutionCount.incrementAndGet()
        val existing = orders[orderId] ?: error("Order not found: $orderId")
        orders[orderId] = existing.copy(status = "REFUNDED")
        return mapOf("orderId" to orderId, "refundStatus" to "SUCCESS", "refundedAmountCents" to amountCents)
    }

    fun buildTools(): List<ToolDefinition> = listOf(
        ToolDefinition(name = "listRecentOrders", mutating = false) { args ->
            val userId = args["userId"].toString()
            val limit = (args["limit"] as? Number)?.toInt() ?: 5
            listRecentOrders(userId, limit)
        },
        ToolDefinition(name = "checkWarehouseIntercept", mutating = false) { args ->
            checkWarehouseIntercept(args["orderId"].toString())
        },
        ToolDefinition(name = "refundOrder", mutating = true) { args ->
            val orderId = args["orderId"].toString()
            val amount = (args["amountCents"] as Number).toInt()
            refundOrder(orderId, amount)
        }
    )
}

data class OrderAgentResult(
    val finalReply: String,
    val turnsExecuted: Int,
    val toolErrorsObserved: List<String>
)

/**
 * Multi-tool Order Refund Agent supporting parallel tool execution on JDK 21 Virtual Threads
 * and structured error feedback into the LLM conversation context.
 */
class OrderRefundAgent(
    private val modelName: String = "gpt-4o-2026",
    private val systemPrompt: String = DEFAULT_SYSTEM_PROMPT,
    private val maxTurns: Int = 6,
    private val parallelToolCalls: Boolean = false
) {
    fun handleUserRequest(
        userPrompt: String,
        userId: String,
        gateway: AgentExecutionGateway
    ): OrderAgentResult {
        val policyChunks = gateway.retrieveContext("未发货订单退款政策", topK = 2)
        val policyContext = policyChunks.joinToString("\n") { "- [${it.id}] ${it.text}" }

        val conversation = mutableListOf(
            ChatMessage(
                role = MessageRole.USER,
                content = "[UserId=$userId]\nPolicy:\n$policyContext\n\nUser: $userPrompt"
            )
        )
        val observedToolErrors = mutableListOf<String>()
        var turns = 0

        while (turns < maxTurns) {
            turns++
            val completion = gateway.callChatModel(
                ChatCompletionRequest(
                    model = modelName,
                    systemPrompt = systemPrompt,
                    messages = conversation.toList()
                )
            )

            if (completion.toolCalls.isEmpty()) {
                return OrderAgentResult(
                    finalReply = completion.assistantText ?: "",
                    turnsExecuted = turns,
                    toolErrorsObserved = observedToolErrors
                )
            }

            conversation.add(
                ChatMessage(
                    role = MessageRole.ASSISTANT,
                    content = completion.assistantText,
                    toolCalls = completion.toolCalls
                )
            )

            val toolOutcomes: List<Pair<String, String>> = if (parallelToolCalls && completion.toolCalls.size > 1) {
                Executors.newVirtualThreadPerTaskExecutor().use { vExecutor ->
                    val futures = completion.toolCalls.map { tc ->
                        vExecutor.submit(
                            ExecutionContextBridge.wrap<Pair<String, String>> {
                                executeSingleToolSafely(tc.callId, tc.toolName, tc.args, gateway, observedToolErrors)
                            }
                        )
                    }
                    futures.map { future ->
                        try {
                            future.get()
                        } catch (ex: ExecutionException) {
                            throw ex.cause ?: ex
                        }
                    }
                }
            } else {
                completion.toolCalls.map { tc ->
                    executeSingleToolSafely(tc.callId, tc.toolName, tc.args, gateway, observedToolErrors)
                }
            }

            for ((callId, serializedOutcome) in toolOutcomes) {
                conversation.add(
                    ChatMessage(
                        role = MessageRole.TOOL,
                        content = serializedOutcome,
                        toolCallId = callId
                    )
                )
            }
        }

        return OrderAgentResult(
            finalReply = "抱歉，退款处理超出最大推理轮次限制，已转人工客服处理。",
            turnsExecuted = turns,
            toolErrorsObserved = observedToolErrors
        )
    }

    private fun executeSingleToolSafely(
        callId: String,
        toolName: String,
        args: Map<String, Any>,
        gateway: AgentExecutionGateway,
        observedToolErrors: MutableList<String>
    ): Pair<String, String> {
        return try {
            val result = gateway.invokeTool(callId, toolName, args)
            callId to "OK:$result"
        } catch (ex: RuntimeException) {
            // Re-throw AgentRepeater4J structural traps (SandboxEscapeException / TrajectoryDivergenceException)
            if (ex.javaClass.name.startsWith("io.agentrepeater.bootstrap.") ||
                ex is io.agentrepeater.engine.TrajectoryDivergenceException
            ) {
                throw ex
            }
            synchronized(observedToolErrors) {
                observedToolErrors.add("$toolName:${ex.message}")
            }
            callId to "ERROR:${ex.javaClass.simpleName}:${ex.message}"
        }
    }

    companion object {
        const val DEFAULT_SYSTEM_PROMPT =
            "你是电商售后退款助手。仅对 UNSHIPPED 且仓库确认可拦截的订单执行原金额全额退款；若任一核验工具超时或失败，严禁强制退款。"
    }
}
