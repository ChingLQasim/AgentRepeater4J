package io.agentrepeater.protocol.model;

public enum SamplingReason {
    FORCED,
    BASELINE_RANDOM,
    TOOL_ERROR,
    LOOP_THRESHOLD_EXCEEDED,
    TIMEOUT,
    USER_FEEDBACK_NEGATIVE
}
