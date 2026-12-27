# AgentRepeater4J Architecture & Engineering Handoff

> **定位**：面向 JVM 企业级 AI Agent 应用（`Spring AI` / `LangChain4j` / `JetBrains Koog`）的 **零侵入字节码流量录制、世界状态虚拟化回放与轨迹分叉对比（Trajectory DAG Diff）测试引擎**。  
> **技术栈**：`Java 21`（`-javaagent` ByteBuddy 插桩与沙箱围栏） + `Kotlin 2.1`（三模式语义回放引擎与 JUnit 5 / Chaos DSL） + `TypeScript`（轨迹 DAG Diff 可视化面板与 MCP 桥接服务）。

---

## 1. Project Positioning & Non-Negotiable Invariants

- **GitHub Repository**: [https://github.com/ChingLQasim/AgentRepeater4J](https://github.com/ChingLQasim/AgentRepeater4J) (`main` branch)
- **License**: `MIT + No Capture License (MITNC-1.1)`（见根目录 [LICENSE](../LICENSE)，源自 `ChingLQasim/drycommit`）

### 5 条不可妥协的架构不变量（Invariants）

1. **Bootstrap 零依赖不变量**：`:repeater-bootstrap` 必须永远保持 **0 第三方运行时依赖**（仅使用 JDK 标准库），确保可以安全注入 `BootstrapClassLoader` 而不污染宿主应用的 ClassPath。
2. **语义 SPI 虚拟化而非裸 HTTP Body 哈希**：录制与回放边界位于 AI 框架语义层（`ChatModel`、`StreamingChatModel`、`ToolExecutor` / `ToolCallback`、`VectorStore` / `ContentRetriever`），严禁退化为脆弱的 HTTP 请求体精确匹配；`HYBRID_SHADOW` 模式必须支持“真跑新模型 / 新 System Prompt + 冻结外部 RAG & `@Tool` 世界状态”。
3. **回放期沙箱围栏默认武装**：所有回放会话（`OFFLINE_STRICT` / `HYBRID_SHADOW` / `CHAOS_INJECT`）必须通过 `SandboxFenceBridge.arm(...)` 武装线程围栏（`try-with-resources` / `.use` 严格成对关闭），阻断未虚拟化的 JDBC SQL 与非白名单外网 HTTP 副作用逃逸。
4. **落盘前强制脱敏与尾部异常采样**：任何持久化写入 `.acassette.json` 的轨迹必须经过 `PiiRedactor` 脱敏（凭证、API Key、Bearer Token、手机号、邮箱、敏感字段名），生产流量默认采用 `TailSamplingSessionBuffer`（常规流量低采样率丢弃，工具异常 / 连续 Tool Call 死循环 / 超时 / 负面反馈 `100%` 保留）。
5. **外部工作区隔离边界**：`/home/liang/standard` 属于无关的 `OfferPilot` 项目，开发 `AgentRepeater4J` 时**严禁修改**其中任何文件；本机仅以只读方式复用其便携 JDK 21：`/home/liang/standard/.runtime/jdk21`。

---

## 2. Local Environment & Build Playbook

- **JDK 21 路径**：本机全局 `PATH` 未安装 `java` / `mvn` / `gradle`，直接使用便携版：
  `/home/liang/standard/.runtime/jdk21`
- **标准构建与全量测试命令**：
  ```bash
  JAVA_HOME=/home/liang/standard/.runtime/jdk21 ./gradlew check --no-daemon
  ```
- **Gradle 插件仓库顺序说明**：[settings.gradle.kts](../settings.gradle.kts) 已将 `mavenCentral()` 置于 `gradlePluginPortal()` 之前，用于规避 `plugins-artifacts.gradle.org` 偶尔出现的 TLS 握手中断问题，请勿回退该顺序。
- **Git 提交身份配置**：仓库本地已配置为：
  `LiangQin <38273470+ChingLQasim@users.noreply.github.com>`

---

## 3. Phase 1 Completed Inventory

> 当前状态：**已落地并通过全量验收**（`main` 分支首提交 `adc832d`，11/11 JUnit 5 测试全绿，0 编译警告）。

| Gradle 模块 | 语言 | 核心类 / 资产 | 职责 |
| :--- | :--- | :--- | :--- |
| `:repeater-bootstrap` | Java 21 (0 deps) | `ExecutionContextBridge`, `SandboxFenceBridge`, `SandboxEscapeException`, `AdviceDispatcher` | `BootstrapClassLoader` 无锁桥接、JDK 21 Virtual Threads 因果父子链路传播、JDBC/HTTP 回放防逃逸围栏 |
| `:repeater-protocol` | Java 21 | `AgentCassette`, sealed `CassetteNode` (`RagRetrieveNode`, `LlmTurnNode`, `ToolExecNode`), `SamplingReason`, `EntryInput`, `CanonicalJsonHasher`, `PiiRedactor`, `TailSamplingSessionBuffer`, `CassetteCodec` | 语言无关 `.acassette.json` v1.0 因果图模型、AST 字典序/数值归一哈希、敏感信息脱敏、尾部异常采样环形缓冲 |
| `:repeater-engine` | Kotlin 2.1 | `ReplayMode` (`OFFLINE_STRICT`, `HYBRID_SHADOW`, `CHAOS_INJECT`), `ReplayConfig`, `AgentSpiContracts`, `SemanticToolMatcher`, `ExplicitAgentRecorder`, `ReplaySession`, `TrajectoryDivergenceReport`, `ChaosPolicy` | 三模式状态机、三层语义匹配（L1 AST 哈希 / L2 只读状态袋 + 严格因果写屏障 / L3 越界分叉捕获）、显式 DAG 录制器 |
| `:repeater-junit5` | Kotlin 2.1 | `@AgentReplayTest`, `AgentReplayExtension`, `ChaosReplayDsl` (`runWithChaos`, `injectFault`, `assertTrajectory`) | JUnit 5 参数注入扩展与确定性混沌故障注入 / 轨迹断言 Kotlin DSL |
| `:repeater-javaagent` | Java 21 | `AgentRepeaterPremain` (`premain` / `agentmain`) | `-javaagent` 入口骨架，JAR Manifest 已声明 `Can-Redefine-Classes` 与 `Can-Retransform-Classes` |
| `:examples:order-refund-agent-demo` | Kotlin 2.1 | `OrderRefundAgent`, `JdbcOrderRepository`, `refund_flow.acassette.json`, `OrderRefundAgentReplayTest` | 虚拟线程并发工具 DAG 录制脱敏、`OFFLINE_STRICT` 零 DB + JDBC 逃逸拦截、`HYBRID_SHADOW` 乱序只读容忍与 Token 降幅对比、金额篡改分叉拦截、仓配超时防死循环（5 个端到端用例） |

---

## 4. Phase 2 Engineering Specification (`repeater-javaagent` 零侵入字节码插桩)

> **下一里程碑目标**：业务应用**不引入任何 `io.agentrepeater.*` 依赖、不改一行代码**，仅通过 JVM 参数 `-javaagent:agent-repeater4j.jar=...` 即可实现自动录制脱敏 `.acassette.json` 与回放期真实 JDBC/HTTP 防逃逸拦截。

### 4.1 双层 ClassLoader 隔离架构

1. **Bootstrap 注入层（`BootstrapClassLoader`）**：
   - 将 `repeater-bootstrap.jar` 内嵌于 agent fat-jar（或在 `premain` 启动时解压至临时目录 / 通过 `bootstrapJar=` 参数显式指定），调用 `Instrumentation.appendToBootstrapClassLoaderSearch(new JarFile(...))` 注入 `BootstrapClassLoader`。
2. **自定义隔离层（`RepeaterAgentClassLoader`）**：
   - 继承 `URLClassLoader`，用于装载 `repeater-agent-core`、ByteBuddy、Jackson 等所有依赖。
   - **委派策略（Parent-First 白名单 + Parent-Last 隔离）**：
     - 对 `java.*`、`javax.*`、`jdk.*`、`sun.*`、`io.agentrepeater.bootstrap.*` 严格走 **Parent-First**，保证 JDK 核心类型与桥接接口跨 ClassLoader 类型唯一；
     - 对 Agent 自身依赖包（ByteBuddy、Jackson、协议实现等）走 **Parent-Last**（可配合 Gradle Shadow relocate），彻底避免与宿主 Spring Boot / LangChain4j 的 Jackson / ByteBuddy 版本冲突（`NoSuchMethodError` / `LinkageError`）。
   - **运行时桥接**：在 `RepeaterAgentClassLoader` 中初始化实现了 `AdviceDispatcher.SpiHandler` 的录制/回放运行时，并调用 `AdviceDispatcher.install(handler)` 注册到 `BootstrapClassLoader` 的无锁 `AtomicReference`。

### 4.2 ByteBuddy SPI 转换器与 Advice 约束

- **Advice 类依赖红线**：所有注入目标类字节码的 `@Advice.OnMethodEnter` / `@Advice.OnMethodExit` 方法体中，**只允许引用 JDK 类与 `io.agentrepeater.bootstrap.*`**（`AdviceDispatcher`、`SandboxFenceBridge`、`ExecutionContextBridge`），严禁直接引用 `repeater-protocol`、`repeater-engine` 或 Jackson。
- **短路虚拟化支持**：方法入口统一使用：
  ```java
  @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class)
  ```
  当 `AdviceDispatcher.current().onBeforeCall(...)` 返回 `InvocationOutcome.shortCircuit() == true` 时，跳过原方法体并在 `@Advice.OnMethodExit` 中将 `@Advice.Return(readOnly = false)` 替换为 `virtualizedReturnValue`。
- **防重入与防循环加载**：
  - 在 `AdviceDispatcher` / Advice 入口维护 `ThreadLocal<Boolean>` 重入守卫，防止插桩回调内部触发同类方法导致 `StackOverflowError`；
  - `AgentBuilder.ignore(...)` 必须排除 `io.agentrepeater.*`、`java.lang.*`、`net.bytebuddy.*` 及代理生成类，防止 `ClassCircularityError`。

#### 目标语义插桩点清单

1. **Spring AI SPI**
   - `org.springframework.ai.chat.model.ChatModel#call`
   - `org.springframework.ai.chat.model.StreamingChatModel#stream`（在响应式 `Flux<ChatResponse>` 订阅边界聚合完整语义帧，记录 `ttftMs` 与 `chunkIntervalsMs`）
   - `org.springframework.ai.tool.ToolCallback#call`
   - `org.springframework.ai.model.tool.ToolCallingManager#executeToolCalls`
   - `org.springframework.ai.vectorstore.VectorStore#similaritySearch`
2. **LangChain4j SPI**
   - `dev.langchain4j.model.chat.ChatModel#chat`
   - `dev.langchain4j.model.chat.StreamingChatModel#chat`
   - `dev.langchain4j.service.tool.ToolExecutor#execute`
   - `dev.langchain4j.rag.content.retriever.ContentRetriever#retrieve`
3. **字节码级沙箱防逃逸围栏（Sandbox Fence）**
   - **JDBC**：匹配实现 `java.sql.Connection#prepareStatement` 与 `java.sql.Statement#execute*` 的具体驱动类（如 H2 / PostgreSQL / MySQL），调用 `SandboxFenceBridge.checkJdbc(sql)`。
   - **HTTP**：拦截 `java.net.http.HttpClient#send` / `sendAsync`（后续可扩展 OkHttp / Netty），调用 `SandboxFenceBridge.checkHttp(uri.getHost(), uri.toString())`（`HYBRID_SHADOW` 模式下自动放行白名单 LLM Host）。

### 4.3 Phase 2 强制验收标准（Forked-JVM Integration Tests）

1. **独立 Agent 产物构建**：提供 `:repeater-javaagent:shadowJar`（或等效 fat-jar 任务），产出可单独挂载的 `-javaagent` JAR。
2. **零侵入自动录制验收**：通过 JUnit Forked-JVM（`jvmArgs("-javaagent:...")`）启动测试 Demo，业务代码包含 **0 行 `io.agentrepeater.*` import**；在 `-javaagent:...=mode=record,...` 下执行后自动产出经过 PII 脱敏且结构合法的 `.acassette.json`。
3. **真实 JDBC 驱动围栏验收**：引入内存数据库驱动（如 H2）执行真实 SQL，业务代码**不手动调用** `SandboxFenceBridge.checkJdbc()`，验证武装回放围栏后由 ByteBuddy 字节码 Advice 自动抛出 `SandboxEscapeException`。
4. **ClassLoader 隔离验收**：验证宿主 Application ClassLoader 无法直接解析 Agent 内部 relocate/隔离的第三方依赖，且与宿主自带版本共存无 `LinkageError`。

---

## 5. Phase 3 & Phase 4 Specifications (TypeScript Tooling)

### 5.1 Phase 3：`web-ts/repeater-ui`（轨迹分叉可视化面板）

- **技术栈**：React + TypeScript + XYFlow（DAG 渲染） + pnpm workspace。
- **核心算法与视图**：
  - 基于 **DAG 树编辑距离 / 节点对齐算法** 并排对比 Baseline 录像与 Candidate `TrajectoryDivergenceReport`；
  - 节点着色语义：绿色（`MATCHED` 完全一致）、黄色（`REORDERED` / `IDEMPOTENT_READ_REUSE` 乱序或幂等复用）、红色（`ARGS_DRIFT` / `UNEXPECTED_TOOL` / `MISSING_WRITE` 参数漂移或幻觉越界），点击节点展开字段级 JSON Diff 与 Token 涨跌统计。
- **CI 交付形态**：支持导出**单文件零后端静态 HTML 报告**，可直接作为 GitHub Actions Artifact 或 PR 评论预览。

### 5.2 Phase 4：`web-ts/repeater-mcp-server`（`@agent-repeater/mcp-server`）

- 暴露标准化 MCP 工具供 Cursor / Claude Code / Antigravity 调用：
  - `list_failed_cassettes`：扫描并列出异常采样（`TOOL_ERROR` / `LOOP_THRESHOLD_EXCEEDED` / `TIMEOUT`）的录像带摘要；
  - `get_divergence_context`：读取指定录像带的分叉报告、失败节点上下文与预期/实际参数 Diff；
  - `inspect_tool_io`：按 `nodeId` 或 `toolName` 查看脱敏后的工具入参与快照返回。
- 目标闭环：**线上异常自动采样落盘 -> Coding Agent 读取 MCP 定位缺陷并修改 Java/Kotlin 代码 -> 本地 JUnit 5 `@AgentReplayTest` 零成本回放验证**。

---

## 6. Known Pitfalls & Lessons Learned

1. **`ExecutionContextBridge.advanceFrontier(...)` 调用时机**：必须在 `ExecutionContextBridge.enterNode(nodeId).use { ... }` **退出之后**调用。如果在 `.use` 内部调用，代码块结束时 `EnteredNode.close()` 会恢复进入前的 `ThreadLocal` 快照，导致刚刚推进的因果前沿被静默回滚。
2. **`SandboxFenceBridge` 线程继承与清理**：底层采用 `InheritableThreadLocal` 以自动覆盖平台子线程与 JDK 21 Virtual Threads；任何 `arm(...)` 调用必须包裹在 `try-with-resources` / Kotlin `.use { ... }` 中，避免测试间围栏泄漏导致后续用例误报 `SandboxEscapeException`。
3. **`ChaosReplayDsl` 下的写屏障自动放宽**：当 `ReplaySession` 存在注入的 `chaosRules` 时，引擎会自动将 `enforceAllRecordedWritesCompleted` 设为 `false`，确保 Agent 在上游工具超时时能够安全中止/降级转人工而不会误触发 `MISSING_EXPECTED_WRITE`。
