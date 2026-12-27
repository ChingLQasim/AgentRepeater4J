package io.agentrepeater.protocol.model;

import java.util.List;
import java.util.Map;
import java.util.Objects;

public record RagRetrieveNode(
        String nodeId,
        List<String> parentIds,
        String kind,
        String component,
        String query,
        int topK,
        List<RagChunk> chunks,
        long durationMs
) implements CassetteNode {

    public static final String KIND = "RAG_RETRIEVE";

    public RagRetrieveNode {
        Objects.requireNonNull(nodeId, "nodeId");
        parentIds = parentIds == null ? List.of() : List.copyOf(parentIds);
        kind = KIND;
        chunks = chunks == null ? List.of() : List.copyOf(chunks);
    }

    public RagRetrieveNode(
            String nodeId,
            List<String> parentIds,
            String component,
            String query,
            int topK,
            List<RagChunk> chunks,
            long durationMs
    ) {
        this(nodeId, parentIds, KIND, component, query, topK, chunks, durationMs);
    }

    public record RagChunk(String id, double score, String text, Map<String, Object> metadata) {
        public RagChunk {
            metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        }

        public RagChunk(String id, double score, String text) {
            this(id, score, text, Map.of());
        }
    }
}
