package io.agentrepeater.protocol.model;

import java.util.Map;

public record EntryInput(
        String userPrompt,
        String sessionId,
        Map<String, Object> attributes
) {
    public EntryInput {
        attributes = attributes == null ? Map.of() : Map.copyOf(attributes);
    }

    public EntryInput(String userPrompt, String sessionId) {
        this(userPrompt, sessionId, Map.of());
    }
}
