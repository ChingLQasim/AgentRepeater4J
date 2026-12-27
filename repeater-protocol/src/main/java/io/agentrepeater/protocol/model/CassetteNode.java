package io.agentrepeater.protocol.model;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

import java.util.List;

@JsonTypeInfo(
        use = JsonTypeInfo.Id.NAME,
        include = JsonTypeInfo.As.EXISTING_PROPERTY,
        property = "kind",
        visible = true
)
@JsonSubTypes({
        @JsonSubTypes.Type(value = RagRetrieveNode.class, name = RagRetrieveNode.KIND),
        @JsonSubTypes.Type(value = LlmTurnNode.class, name = LlmTurnNode.KIND),
        @JsonSubTypes.Type(value = ToolExecNode.class, name = ToolExecNode.KIND)
})
public sealed interface CassetteNode permits RagRetrieveNode, LlmTurnNode, ToolExecNode {
    String nodeId();

    List<String> parentIds();

    String kind();

    long durationMs();
}
