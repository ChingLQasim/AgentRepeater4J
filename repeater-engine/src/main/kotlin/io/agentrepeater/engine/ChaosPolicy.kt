package io.agentrepeater.engine

sealed interface ChaosAction {
    data class ThrowException(val exceptionFactory: () -> RuntimeException, val description: String) : ChaosAction
    data class ReturnOverride(val payload: Any?, val description: String) : ChaosAction
}

data class ChaosFaultRule(
    val toolName: String,
    val onCall: Int = 1,
    val action: ChaosAction
)
