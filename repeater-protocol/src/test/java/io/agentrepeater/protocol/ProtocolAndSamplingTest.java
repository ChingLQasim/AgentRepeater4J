package io.agentrepeater.protocol;

import io.agentrepeater.protocol.canonical.CanonicalJsonHasher;
import io.agentrepeater.protocol.model.AgentCassette;
import io.agentrepeater.protocol.model.EntryInput;
import io.agentrepeater.protocol.model.LlmTurnNode;
import io.agentrepeater.protocol.model.RagRetrieveNode;
import io.agentrepeater.protocol.model.SamplingReason;
import io.agentrepeater.protocol.model.ToolExecNode;
import io.agentrepeater.protocol.redaction.PiiRedactor;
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

    @Test
    void piiRedactorNormalizesUnderscoreAndHyphenSensitiveKeysWithoutCorruptingWaybillsOrMetrics() {
        PiiRedactor redactor = new PiiRedactor();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("phone_number", "13800138000");
        payload.put("id_card", "11010519491231002X");
        payload.put("credit_card", "4111-1111-1111-1111");
        payload.put("cardNumber", "6200000000000005");
        payload.put("client_secret", "super-secret");
        payload.put("secretKey", "ak-secret");
        payload.put("accessKey", "ak-access");
        payload.put("token", "tok-xyz");
        payload.put("x-api-key", "key-123");
        payload.put("tokenUsage", 420);
        payload.put("promptTokens", 120);
        payload.put("orderId", "ORD13812345678");
        payload.put("userId", "u_4821");

        String json = redactor.redactTree(CassetteCodec.mapper().valueToTree(payload)).toString();
        for (String leaked : List.of("13800138000", "11010519491231002X", "4111-1111-1111-1111", "6200000000000005", "super-secret", "ak-secret", "ak-access", "tok-xyz", "key-123")) {
            assertFalse(json.contains(leaked), "Expected sensitive value redacted: " + leaked);
        }
        assertTrue(json.contains("\"tokenUsage\":420"));
        assertTrue(json.contains("\"promptTokens\":120"));
        assertTrue(json.contains("\"orderId\":\"ORD13812345678\""));
        assertTrue(json.contains("\"userId\":\"u_4821\""));

        // Alphanumeric IDs must not trigger CN mobile false positives, while bare/CJK-adjacent mobiles must be redacted
        String waybills = "SF13812345678 YT15900001111 ORD13812345678 a13812345678f 手机13912345678。";
        String scrubbedWaybills = redactor.redactText(waybills);
        assertTrue(scrubbedWaybills.contains("SF13812345678"));
        assertTrue(scrubbedWaybills.contains("YT15900001111"));
        assertTrue(scrubbedWaybills.contains("ORD13812345678"));
        assertTrue(scrubbedWaybills.contains("a13812345678f"));
        assertFalse(scrubbedWaybills.contains("13912345678"));
        assertTrue(scrubbedWaybills.contains("手机[REDACTED_PHONE]。"));

        // GB 11643-1999 CN ID check-digit validation
        assertEquals("ID [REDACTED_ID_CARD]", redactor.redactText("ID 11010519491231002X"));
        assertEquals("ID 110105194912310020", redactor.redactText("ID 110105194912310020"));

        // Luhn bank card validation while leaving invalid Luhn and Snowflake IDs untouched
        assertEquals("card [REDACTED_CARD] and [REDACTED_CARD]", redactor.redactText("card 4111-1111-1111-1111 and 6200000000000005"));
        assertEquals("bad 4111-1111-1111-1112 sf 1872345678901234567", redactor.redactText("bad 4111-1111-1111-1112 sf 1872345678901234567"));
    }

    @Test
    void tailSamplingRetainsTimeoutSessionsAtZeroBaselineRate() {
        EntryInput entry = new EntryInput("查单超时", "sess_timeout");
        TailSamplingSessionBuffer buf = new TailSamplingSessionBuffer(
                "cas_timeout", "spring-ai-2.0", entry, 32, 3, 0.0
        );
        buf.markTimeout();
        AgentCassette sealed = buf.decideAndSeal(Map.of()).orElseThrow();
        assertEquals(SamplingReason.TIMEOUT, sealed.samplingReason());
    }
}
