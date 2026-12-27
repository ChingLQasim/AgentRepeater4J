package io.agentrepeater.protocol.model;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public record LlmTurnNode(
        String nodeId,
        List<String> parentIds,
        String kind,
        String model,
        String systemPromptHash,
        boolean streamed,
        Long ttftMs,
        List<Long> chunkIntervalsMs,
        String assistantText,
        List<ToolCallRequest> toolCallsRequested,
        TokenUsage tokenUsage,
        long durationMs
) implements CassetteNode {

    public static final String KIND = "LLM_TURN";

    public LlmTurnNode {
        Objects.requireNonNull(nodeId, "nodeId");
        parentIds = parentIds == null ? List.of() : List.copyOf(parentIds);
        kind = KIND;
        chunkIntervalsMs = chunkIntervalsMs == null ? List.of() : List.copyOf(chunkIntervalsMs);
        toolCallsRequested = toolCallsRequested == null ? List.of() : List.copyOf(toolCallsRequested);
        tokenUsage = tokenUsage == null ? new TokenUsage(0, 0) : tokenUsage;
    }

    public LlmTurnNode(
            String nodeId,
            List<String> parentIds,
            String model,
            String systemPromptHash,
            boolean streamed,
            Long ttftMs,
            String assistantText,
            List<ToolCallRequest> toolCallsRequested,
            TokenUsage tokenUsage,
            long durationMs
    ) {
        this(
                nodeId,
                parentIds,
                KIND,
                model,
                systemPromptHash,
                streamed,
                ttftMs,
                List.of(),
                assistantText,
                toolCallsRequested,
                tokenUsage,
                durationMs
        );
    }

    public record ToolCallRequest(String callId, String toolName, Map<String, Object> args) {
        public ToolCallRequest {
            Objects.requireNonNull(callId, "callId");
            Objects.requireNonNull(toolName, "toolName");
            args = args == null ? Map.of() : new LinkedHashMap<>(args);
        }
    }

    public record TokenUsage(int input, int output) {
        public int total() {
            return input + output;
        }
    }
}
