# AgentRepeater4J

> **World-state virtualized replay engine & trajectory DAG diff tester for enterprise AI Agents (`Spring AI` / `LangChain4j` / `JetBrains Koog`) — explicit SPI recorder in Phase 1, zero-intrusion `-javaagent` ByteBuddy instrumentation in Phase 2.**

[![License: MITNC-1.1](https://img.shields.io/badge/License-MITNC--1.1-blue.svg)](./LICENSE)
[![Java 21+](https://img.shields.io/badge/Java-21%2B-orange.svg)](https://openjdk.org/projects/jdk/21/)
[![Kotlin 2.1](https://img.shields.io/badge/Kotlin-2.1-7F52FF.svg)](https://kotlinlang.org/)

---

## Why Traditional HTTP VCRs (WireMock / Hoverfly) Break on AI Agents

| Failure Mode of HTTP-Level VCRs | What Happens in Real JVM Agent Systems | How `AgentRepeater4J` Solves It |
| :--- | :--- | :--- |
| **Fragile Request Body Hashing** | Editing a single word in a System Prompt or switching models changes the outbound HTTP payload, immediately failing with `404 No Stub Matched`. | **Semantic SPI Virtualization (`HYBRID_SHADOW`)**: Executes the **live candidate LLM / Prompt** while freezing external **RAG chunks & `@Tool` snapshots** from `.acassette.json`. |
| **Reordered / Parallel Tool Calls & JSON Drift** | A newer model calls `Tool B` before `Tool A` (or concurrently on Virtual Threads), or emits `limit: 5.0` with a new `requestId`. | **3-Tier Semantic Tool Matcher**: AST key-sorting & numeric normalization (L1), order-independent read state bag + strict causal write barrier (L2), and field-level Divergence Trap (L3). |
| **Uncontrolled Local `@Tool` Side-Effect Escape** | JVM `@Tool` methods often call local Spring `@Service` / JDBC repositories directly without crossing an external HTTP proxy. | **Bootstrap Sandbox Fence (`SandboxFenceBridge`)**: Blocks unvirtualized JDBC SQL or non-whitelisted outbound HTTP escapes during CI replay with `SandboxEscapeException` (explicit repository guards in Phase 1; automatic ByteBuddy hooks in Phase 2). |
| **Production Recording Overhead** | Recording 100% of multi-turn streaming sessions wastes disk I/O and risks leaking customer PII / API keys. | **Tail-Based Error Sampling + PII Redactor**: Bounded in-memory ring buffer per session (`1%` normal sample rate, **100% auto-flush** on tool errors, runaway tool-call loops, timeouts, or session errors) with best-effort PII/token scrubbing (not a substitute for manual review). |

---

## Architecture & Module Layout

For the full architecture invariants, Phase 2 `-javaagent` bytecode instrumentation specification, Phase 3-4 TypeScript tooling specs, and local build handoff playbook, see [docs/ARCHITECTURE.md](./docs/ARCHITECTURE.md).

```text
AgentRepeater4J/
├── repeater-bootstrap/        # [Pure Java 21, 0 deps] BootstrapClassLoader bridge, Virtual-Thread causal DAG carrier & JDBC/HTTP Sandbox Fence
├── repeater-protocol/         # [Java 21] .acassette.json v1.0 DAG schema, CanonicalJsonHasher, PiiRedactor, TailSamplingSessionBuffer
├── repeater-engine/           # [Kotlin 2.1] 3-mode ReplaySession (OFFLINE_STRICT / HYBRID_SHADOW / CHAOS_INJECT) & SemanticToolMatcher
├── repeater-junit5/           # [Kotlin 2.1] JUnit 5 @AgentReplayTest extension & deterministic Chaos Fault Injection / Trajectory DSL
├── repeater-javaagent/        # [Java 21] -javaagent premain/agentmain entry with BootstrapClassLoader isolation
├── examples/
│   └── order-refund-agent-demo/ # End-to-end multi-tool Order Refund Agent + 5-scenario JUnit 5 acceptance suite
└── web-ts/
    ├── repeater-ui/           # [TypeScript] Trajectory DAG divergence viewer & static CI HTML report (Phase 3)
    └── repeater-mcp-server/   # [TypeScript] MCP server exposing failed cassettes to AI coding assistants (Phase 4)
```

---

## Quick Example: JUnit 5 Shadow Regression & Chaos Fault Injection

```kotlin
@AgentReplayTest(
    cassette = "cassettes/refund_flow.acassette.json",
    mode = ReplayMode.CHAOS_INJECT
)
fun `should degrade gracefully without infinite loop when warehouse intercept tool times out`(
    session: ReplaySession
) {
    session.withLiveChatModel(candidateModel)

    session.runWithChaos<OrderAgentResult> {
        injectFault(tool = "checkWarehouseIntercept", onCall = 1) {
            throwTimeoutAfter(200.milliseconds)
        }
        executeAgent { gateway ->
            orderRefundAgent.handleUserRequest(
                session.entryInput.userPrompt,
                session.entryInput.sessionId,
                gateway
            )
        }
        assertTrajectory {
            maxLlmTurns(4)
            noRepeatedIdenticalToolCalls()
            toolWasCalled("listRecentOrders", expectedTimes = 1)
            toolWasNotCalled("refundOrder")
        }
    }
}
```

---

## Build & Run Acceptance Suite

Requires **JDK 21+**:

```bash
./gradlew check --no-daemon
```

---

## Roadmap

- [x] **Phase 1 — Protocol, Core 3-Mode Replay Engine & JUnit 5 Chaos DSL**: `.acassette.json` Causal DAG schema, `CanonicalJsonHasher`, `PiiRedactor`, `TailSamplingSessionBuffer`, `SandboxFenceBridge`, `OFFLINE_STRICT` / `HYBRID_SHADOW` / `CHAOS_INJECT` replay engine, `@AgentReplayTest`, and `order-refund-agent-demo`.
- [ ] **Phase 2 — Zero-Intrusion `-javaagent` Bytecode Instrumentation**: ByteBuddy SPI transformers for Spring AI (`ChatModel`, `ToolCallingManager`, `VectorStore`), LangChain4j (`ChatModel`, `StreamingChatModel`, `ToolExecutor`, `ContentRetriever`), and `java.sql.Connection` Sandbox Fence.
- [ ] **Phase 3 — TypeScript Trajectory DAG Diff UI**: React + XYFlow side-by-side DAG comparison viewer & zero-backend static HTML report for GitHub Actions PRs.
- [ ] **Phase 4 — `@agent-repeater/mcp-server`**: Self-healing closed loop allowing Cursor / Claude Code / Antigravity to inspect failed production `.acassette.json` traces, patch Java/Kotlin code, and verify via JUnit 5 replay.

---

## License

Licensed under the **MIT + No Capture License (MITNC-1.1)**. See [LICENSE](./LICENSE) for full terms.
