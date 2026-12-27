package io.agentrepeater.protocol.model;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public record ToolExecNode(
        String nodeId,
        List<String> parentIds,
        String kind,
        String callId,
        String toolName,
        boolean mutating,
        Map<String, Object> args,
        String canonicalArgsHash,
        Object result,
        String errorType,
        String errorMessage,
        long durationMs
) implements CassetteNode {

    public static final String KIND = "TOOL_EXEC";

    public ToolExecNode {
        Objects.requireNonNull(nodeId, "nodeId");
        Objects.requireNonNull(toolName, "toolName");
        parentIds = parentIds == null ? List.of() : List.copyOf(parentIds);
        kind = KIND;
        args = args == null ? Map.of() : new LinkedHashMap<>(args);
    }

    public ToolExecNode(
            String nodeId,
            List<String> parentIds,
            String callId,
            String toolName,
            boolean mutating,
            Map<String, Object> args,
            String canonicalArgsHash,
            Object result,
            String errorType,
            String errorMessage,
            long durationMs
    ) {
        this(
                nodeId,
                parentIds,
                KIND,
                callId,
                toolName,
                mutating,
                args,
                canonicalArgsHash,
                result,
                errorType,
                errorMessage,
                durationMs
        );
    }

    public boolean failed() {
        return errorType != null && !errorType.isBlank();
    }
}
