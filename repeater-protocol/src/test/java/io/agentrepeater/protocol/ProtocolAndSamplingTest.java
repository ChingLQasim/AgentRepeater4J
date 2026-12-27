package io.agentrepeater.protocol;

import io.agentrepeater.protocol.canonical.CanonicalJsonHasher;
import io.agentrepeater.protocol.model.AgentCassette;
import io.agentrepeater.protocol.model.EntryInput;
import io.agentrepeater.protocol.model.LlmTurnNode;
import io.agentrepeater.protocol.model.RagRetrieveNode;
import io.agentrepeater.protocol.model.SamplingReason;
import io.agentrepeater.protocol.model.ToolExecNode;
import io.agentrepeater.protocol.sampling.TailSamplingSessionBuffer;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProtocolAndSamplingTest {

    @Test
    void canonicalJsonHasherIgnoresKeyOrderFloatScaleAndVolatileFields() {
        Map<String, Object> callA = new LinkedHashMap<>();
        callA.put("limit", 5);
        callA.put("userId", "u_4821");
        callA.put("requestId", "req-001");
        callA.put("optionalFilter", null);

        Map<String, Object> callB = new LinkedHashMap<>();
        callB.put("userId", "u_4821");
        callB.put("timestamp", 1766820000L);
        callB.put("limit", 5.00);

        assertEquals(CanonicalJsonHasher.canonicalize(callA), CanonicalJsonHasher.canonicalize(callB));
        assertEquals(CanonicalJsonHasher.hash(callA), CanonicalJsonHasher.hash(callB));
    }

    @Test
    void piiRedactorScrubsSensitiveFieldsAndEmbeddedSecretsDuringSerialization() {
        EntryInput input = new EntryInput(
                "我是 user@example.com，手机号 13812345678，Token 是 Bearer eyJhbGciOiJIUzI1NiJ9.secret",
                "sess_01",
                Map.of("apiKey", "sk-live-1234567890abcdef1234")
        );
        ToolExecNode toolNode = new ToolExecNode(
                "n1",
                List.of(),
                "tc_1",
                "lookupCustomer",
                false,
                Map.of("phone", "13812345678", "userId", "u_4821"),
                "sha256:abc",
                Map.of("email", "vip@corp.cn", "tier", "GOLD"),
                null,
                null,
                9L
        );
        AgentCassette raw = new AgentCassette(
                "1.0",
                "cas_pii_01",
                null,
                "spring-ai-2.0",
                SamplingReason.FORCED,
                input,
                List.of(toolNode),
                Map.of()
        );

        String json = CassetteCodec.toRedactedJson(raw);
        assertFalse(json.contains("user@example.com"));
        assertFalse(json.contains("vip@corp.cn"));
        assertFalse(json.contains("13812345678"));
        assertFalse(json.contains("sk-live-1234567890abcdef1234"));
        assertFalse(json.contains("eyJhbGciOiJIUzI1NiJ9"));
        assertTrue(json.contains("[REDACTED_EMAIL]"));
        assertTrue(json.contains("[REDACTED_PHONE]"));
        assertTrue(json.contains("[REDACTED_TOKEN]"));
        assertTrue(json.contains("[REDACTED_FIELD]"));

        AgentCassette parsed = CassetteCodec.fromJson(json);
        assertEquals("cas_pii_01", parsed.cassetteId());
        assertEquals(1, parsed.nodes().size());
        assertTrue(parsed.nodes().getFirst() instanceof ToolExecNode);
    }

    @Test
    void tailSamplingDropsNormalTrafficAtZeroRateAndRetainsRunawayLoopsAndToolErrors() {
        EntryInput entry = new EntryInput("查单", "sess_normal");
        TailSamplingSessionBuffer normalBuf = new TailSamplingSessionBuffer(
                "cas_drop", "spring-ai-2.0", entry, 32, 3, 0.0
        );
        normalBuf.recordNode(new RagRetrieveNode("n1", List.of(), "PgVector", "退款规则", 3, List.of(), 10L));
        normalBuf.recordNode(new LlmTurnNode(
                "n2", List.of("n1"), "gpt-4o", "sha256:p1", false, null, "已完成",
                List.of(), new LlmTurnNode.TokenUsage(100, 20), 120L
        ));
        assertTrue(normalBuf.decideAndSeal(Map.of()).isEmpty());

        // Runaway tool-call loop (> 3 consecutive tool turns) -> 100% retained with LOOP_THRESHOLD_EXCEEDED
        TailSamplingSessionBuffer loopBuf = new TailSamplingSessionBuffer(
                "cas_loop", "spring-ai-2.0", entry, 4, 2, 0.0
        );
        for (int i = 1; i <= 5; i++) {
            loopBuf.recordNode(new LlmTurnNode(
                    "n" + i,
                    i == 1 ? List.of() : List.of("n" + (i - 1)),
                    "gpt-4o",
                    "sha256:p1",
                    false,
                    null,
                    null,
                    List.of(new LlmTurnNode.ToolCallRequest("tc_" + i, "queryOrder", Map.of("id", i))),
                    new LlmTurnNode.TokenUsage(50, 15),
                    80L
            ));
        }

        AgentCassette sealed = loopBuf.decideAndSeal(Map.of()).orElseThrow();
        assertEquals(SamplingReason.LOOP_THRESHOLD_EXCEEDED, sealed.samplingReason());
        assertEquals(4, sealed.nodes().size());
        assertEquals("1", sealed.metadata().get("ringBufferEvictedNodes"));
    }
}
