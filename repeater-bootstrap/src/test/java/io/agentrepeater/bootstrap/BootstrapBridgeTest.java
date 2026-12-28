package io.agentrepeater.bootstrap;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BootstrapBridgeTest {

    @AfterEach
    void tearDown() {
        AdviceDispatcher.reset();
    }

    @Test
    void propagatesCausalParentAcrossJdk21VirtualThreads() throws Exception {
        try (var ignored = ExecutionContextBridge.startSession("sess_virtual_01")) {
            ExecutionContextBridge.advanceFrontier(List.of("n1_rag"));

            try (var llmTurn = ExecutionContextBridge.enterNode("n2_llm")) {
                assertEquals(List.of("n1_rag"), llmTurn.parentIds());

                try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                    Future<List<String>> toolA = executor.submit(ExecutionContextBridge.wrap(() -> {
                        try (var t1 = ExecutionContextBridge.enterNode("n3_tool_a")) {
                            return t1.parentIds();
                        }
                    }));
                    Future<List<String>> toolB = executor.submit(ExecutionContextBridge.wrap(() -> {
                        try (var t2 = ExecutionContextBridge.enterNode("n4_tool_b")) {
                            return t2.parentIds();
                        }
                    }));

                    assertEquals(List.of("n2_llm"), toolA.get());
                    assertEquals(List.of("n2_llm"), toolB.get());
                }
            }
        }
    }

    @Test
    void sandboxFenceBlocksJdbcAndUnwhitelistedHttpButAllowsShadowLlmHost() {
        assertFalse(SandboxFenceBridge.isArmed());
        SandboxFenceBridge.checkJdbc("SELECT 1");

        try (var ignored = SandboxFenceBridge.arm("cas_892a", Set.of("api.openai.com"))) {
            assertTrue(SandboxFenceBridge.isArmed());

            // Live LLM host is whitelisted in HYBRID_SHADOW mode
            SandboxFenceBridge.checkHttp("api.openai.com", "https://api.openai.com/v1/chat/completions");

            // Business payment RPC and raw JDBC are strictly blocked
            SandboxEscapeException httpEx = assertThrows(
                    SandboxEscapeException.class,
                    () -> SandboxFenceBridge.checkHttp("payment.internal.svc", "https://payment.internal.svc/refund")
            );
            assertEquals("HTTP", httpEx.channel());
            assertEquals("cas_892a", httpEx.cassetteId());

            SandboxEscapeException jdbcEx = assertThrows(
                    SandboxEscapeException.class,
                    () -> SandboxFenceBridge.checkJdbc("UPDATE orders SET status='REFUNDED' WHERE id=991")
            );
            assertEquals("JDBC", jdbcEx.channel());
        }

        assertFalse(SandboxFenceBridge.isArmed());
    }

    @Test
    void adviceDispatcherSupportsLockFreeVirtualizedShortCircuit() {
        AdviceDispatcher.install(new AdviceDispatcher.SpiHandler() {
            @Override
            public AdviceDispatcher.InvocationOutcome onBeforeCall(
                    String spiKind, String component, String operation, Object[] args) {
                return AdviceDispatcher.InvocationOutcome.virtualized("MOCKED_ORDER_SNAPSHOT", "tok_1");
            }
        });

        var outcome = AdviceDispatcher.current().onBeforeCall("TOOL", "OrderTools", "listRecentOrders", new Object[]{"u_1"});
        assertTrue(outcome.shortCircuit());
        assertEquals("MOCKED_ORDER_SNAPSHOT", outcome.virtualizedReturnValue());
    }

    @Test
    void sandboxFenceDoesNotLeakToReusedFixedThreadPoolWorkerAfterScopeCloses() throws Exception {
        var pool = Executors.newFixedThreadPool(1);
        try {
            try (var ignored = SandboxFenceBridge.arm("cas_pool_01", Set.of())) {
                AtomicBoolean armedInside = new AtomicBoolean(false);
                pool.submit(() -> {
                    armedInside.set(SandboxFenceBridge.isArmed());
                    assertThrows(SandboxEscapeException.class, () -> SandboxFenceBridge.checkJdbc("SELECT 1"));
                }).get();
                assertTrue(armedInside.get());
            }

            assertFalse(SandboxFenceBridge.isArmed());
            pool.submit(() -> {
                assertFalse(SandboxFenceBridge.isArmed());
                assertDoesNotThrow(() -> SandboxFenceBridge.checkJdbc("SELECT 1"));
                assertDoesNotThrow(() -> SandboxFenceBridge.checkHttp("api.example.com", "https://api.example.com/v1"));
            }).get();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void nestedSandboxFenceRestoresOuterScopeAndDoubleCloseIsIdempotent() throws Exception {
        var pool = Executors.newFixedThreadPool(1);
        try {
            try (var outer = SandboxFenceBridge.arm("cas_outer", Set.of("allowed.outer.svc"))) {
                var inner = SandboxFenceBridge.arm("cas_inner", Set.of());
                pool.submit(() -> {
                    assertTrue(SandboxFenceBridge.isArmed());
                    assertThrows(SandboxEscapeException.class,
                            () -> SandboxFenceBridge.checkHttp("allowed.outer.svc", "https://allowed.outer.svc/ok"));
                }).get();

                inner.close();
                inner.close();

                assertTrue(SandboxFenceBridge.isArmed());
                assertDoesNotThrow(() -> SandboxFenceBridge.checkHttp("allowed.outer.svc", "https://allowed.outer.svc/ok"));
                pool.submit(() -> {
                    assertTrue(SandboxFenceBridge.isArmed());
                    assertDoesNotThrow(() -> SandboxFenceBridge.checkHttp("allowed.outer.svc", "https://allowed.outer.svc/ok"));
                }).get();
            }

            assertFalse(SandboxFenceBridge.isArmed());
            pool.submit(() -> {
                assertFalse(SandboxFenceBridge.isArmed());
                assertDoesNotThrow(() -> SandboxFenceBridge.checkJdbc("SELECT 1"));
            }).get();
        } finally {
            pool.shutdownNow();
        }
    }
}
