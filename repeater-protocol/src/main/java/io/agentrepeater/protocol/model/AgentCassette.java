package io.agentrepeater.protocol.model;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Language-agnostic Causal Execution DAG cassette ({@code .acassette.json}).
 */
public record AgentCassette(
        String schemaVersion,
        String cassetteId,
        Instant recordedAt,
        String framework,
        SamplingReason samplingReason,
        EntryInput entryInput,
        List<CassetteNode> nodes,
        Map<String, String> metadata
) {
    public static final String CURRENT_SCHEMA_VERSION = "1.0";

    public AgentCassette {
        schemaVersion = (schemaVersion == null || schemaVersion.isBlank()) ? CURRENT_SCHEMA_VERSION : schemaVersion;
        Objects.requireNonNull(cassetteId, "cassetteId");
        recordedAt = recordedAt == null ? Instant.now() : recordedAt;
        framework = (framework == null || framework.isBlank()) ? "generic-jvm" : framework;
        samplingReason = samplingReason == null ? SamplingReason.FORCED : samplingReason;
        Objects.requireNonNull(entryInput, "entryInput");
        nodes = nodes == null ? List.of() : List.copyOf(nodes);
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    }

    public int totalInputTokens() {
        return nodes.stream()
                .filter(LlmTurnNode.class::isInstance)
                .map(LlmTurnNode.class::cast)
                .mapToInt(n -> n.tokenUsage().input())
                .sum();
    }

    public int totalOutputTokens() {
        return nodes.stream()
                .filter(LlmTurnNode.class::isInstance)
                .map(LlmTurnNode.class::cast)
                .mapToInt(n -> n.tokenUsage().output())
                .sum();
    }
}
