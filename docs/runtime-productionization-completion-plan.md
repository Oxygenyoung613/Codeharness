# CodeHarness Runtime 服务化与可观测性补齐方案

> 状态：历史审计提案；Phase 0～3 及单机增强已实施，当前交付状态请以仓库根目录 `../runtime-productionization-completion-plan.md`、README 和代码为准  
> 审计日期：2026-08-10  
> 范围：可靠工作流 REST、Runtime 统一装配、依赖健康检查、Prometheus/Grafana 闭环与外部依赖降级

## 1. 实施前审计结论（历史记录）

上一版边界描述的方向正确，但需要收紧为以下结论。

| 原判断 | 审计结论 | 准确表述 |
|---|---|---|
| Grafana 需要单独部署和导入 | 基本正确，但当前不仅缺一键部署，工作流指标的默认运行链路也没有闭环 | 已交付 Micrometer 指标出口、Prometheus 抓取模板和可手工导入的 Dashboard；Prometheus/Grafana 栈、容器抓取、自动 provisioning 和告警尚未交付或验收 |
| Runtime HTTP API 没有 `/workflow` REST | 正确 | HTTP 仅有 Thread/Turn/Event 和 `/metrics`；`serve --http` 也没有装配 `WorkflowRuntimeService`、Side-Git 和工作流 SQLite Store |
| 模型、Embedding、浏览器和远程 MCP 依赖外部服务 | 正确，但“自动降级”和“可离线运行”不能笼统宣称 | 状态机、Store、Gate 等内核可以在测试或 Java API 中离线运行；现有交互 CLI 和 `serve --http` 没有 LLM Key 会直接退出 |

### 1.1 Runtime 与 Workflow 是两套启动路径

- 交互 CLI 会创建 `SqliteWorkflowStore`、`WorkflowEngine`、`WorkflowRuntimeService`、Side-Git 和 `/workflow` 命令处理器。
- `serve --http` 只创建 `RuntimeThreadStore` 和普通 headless Agent。
- `POST /v1/threads/{id}/turns` 的输入直接传给普通 Agent，不经过 CLI Slash Command Parser；发送 `/workflow run ...` 只会成为普通文本提示。
- `/v1/threads/{id}/events` 返回的是 Runtime Turn 事件的 SSE 文本快照，响应随后关闭；它既不是 Workflow 迁移事件，也不是真正的持续事件流。
- `/metrics` 与工作流指标 recorder 虽然已经实现，但默认的 `serve --http` 进程不执行可靠工作流，因此开箱即用时工作流相关面板通常没有业务流量。

结论：Workflow REST 和观测闭环应在同一个 Runtime 进程中补齐，而不是分别打补丁。

### 1.2 Dashboard 目前是模板，不是已验收的监控栈

已确认：

- `RuntimeApiServer` 只监听 `127.0.0.1`，`/metrics` 强制使用 Runtime API Key 认证。
- Dashboard JSON 可解析，包含 6 个面板，PromQL 中的指标名与 Micrometer exposition 名称一致。
- 仓库没有 Docker Compose、Prometheus Secret 挂载、Grafana 数据源 provisioning、Dashboard provider、告警规则或 Alertmanager 配置。
- `prometheus.yml` 使用 `host.docker.internal:8080`，但应用只监听 loopback；不同 Docker Desktop 平台是否能代理到宿主 loopback 尚未实测，不应当作可移植保证。

还存在两个口径问题：

1. `rate(paicli_workflow_total[5m])` 是工作流持久化创建速率，不是终态完成吞吐。
2. 当前成功率使用“成功完成速率 / 创建速率”，跨时间窗口时可能失真甚至超过 100%。正确口径应为成功终态数除以全部终态数：

```promql
sum(rate(paicli_workflow_duration_seconds_count{outcome="succeeded"}[5m]))
/
clamp_min(sum(rate(paicli_workflow_duration_seconds_count[5m])), 1e-9)
```

### 1.3 外部依赖的实际降级边界

#### LLM

- 默认 Provider 是 `glm`；若其没有 Key，再按 `glm → deepseek → step → kimi → freellmapi → xfyun → agnes` 选择第一个配置了 Key 的 Provider。
- 选择阶段只检查 Key 是否存在，不探测 Endpoint/Model，也没有请求失败后的自动 Provider 切换。
- 交互 CLI 和 `serve --http` 没有任一 LLM Key 时都会在初始化其他能力前退出。
- 代码不包含本地模型推理运行时；无公网运行仍需本地 OpenAI-compatible Chat 服务。

#### Embedding / RAG

- 默认依赖 `http://localhost:11434` 的 Ollama 和 `nomic-embed-text:latest`。
- `EmbeddingClient` 只读取环境变量和 Java System Property，不读取项目或用户 `.env`，与 `.env.example` 的使用暗示不一致。
- `hybridSearch()` 先做语义检索；Embedding 请求失败时会直接中断，当前不会继续执行 keyword-only 检索。
- `grep_code` 的 ripgrep → Java 扫描降级是另一条实时文本检索路径，不等于 RAG 降级。
- `/index` 会逐文件吞掉 Embedding 异常，随后清空旧索引并写入成功子集；Embedding 全部失败时存在用空索引覆盖旧索引的风险。

#### Browser

- Browser 是 `chrome-devtools-mcp` 能力，不是 JAR 内置浏览器。
- 首次交互启动会生成并尝试运行 `npx -y chrome-devtools-mcp@latest --isolated=true`，因此依赖 Node/npx、包下载或缓存以及 Chrome/Chromium。
- `BrowserSession=ISOLATED` 只表示本地状态，不代表 MCP 或 Chrome 已可用。
- Browser 真正 Ready 应以 MCP Server 为 `READY`、必需工具存在且一次 `list_pages` 调用成功为准。
- `serve --http` 当前完全没有装配 MCP Manager、Browser Session/Guard 或交互式 HITL。

#### MCP

- 单个 Server 的变量展开、Transport 或 Initialize 失败会进入 `ERROR`，交互 CLI 最多等待 8 秒后继续启动，基础工具不以 MCP 为硬依赖。
- 但任一 MCP JSON 配置文件整体损坏会导致配置加载失败；这不是逐 Server 隔离。
- 默认 Chrome MCP 使用 `@latest`，构建不可复现且首次运行通常依赖网络。
- `McpServerManager.start()` 在 Client 完整初始化后才把 Client 保存到 Server；Initialize/ListTools 中途失败时，异常路径可能无法关闭尚未挂载的 Transport，存在子进程泄漏风险。

## 2. 目标架构

```mermaid
flowchart LR
    C["CLI / Web / CI Client"] --> A["Runtime API"]
    A --> Z["认证、Scope、限流、幂等"]
    Z --> T["Thread / Turn Service"]
    Z --> P["Workflow Plan API"]
    Z --> W["Workflow Command API"]
    Z --> H["Health / Capabilities"]

    P --> L["Planner"]
    P --> R["人工审核并冻结 DAG"]
    R --> W
    W --> Q["持久化 Dispatch Queue"]
    Q --> E["WorkflowRuntimeService"]
    E --> S["SQLite State / Events / Artifacts"]
    E --> G["Side-Git + Artifact Gate"]

    T --> D["LLM / Tool / MCP / Browser"]
    E --> D
    H --> D

    E --> M["Micrometer /metrics"]
    D --> M
    M --> PR["Prometheus"]
    PR --> GF["Grafana + Alerts"]
```

首期部署边界明确为单机、单 Runtime 实例、多工作流并发。SQLite 文件不放在多主机共享文件系统上；需要水平多实例时再评估 PostgreSQL/外部队列，不在本轮范围内。

## 3. 分阶段实施计划

### Phase 0：修正事实口径与现有观测模板

预计：0.5～1 人日。

#### 修改项

1. 修正 Dashboard：
   - 将现有 `Workflow throughput` 改名为 `Workflow submissions`；
   - 新增基于 `paicli_workflow_duration_seconds_count` 的终态完成吞吐；
   - 将成功率改为成功终态 / 全部终态；
   - 增加 `up{job="paicli"}`、Workflow P99、LLM error/timeout、Recovery failed 面板。
2. 在观测文档中明确“模板、未完成容器闭环”的状态。
3. 补 `/metrics` HTTP 测试：
   - 无 Key、错误 Key 返回 401；
   - Bearer 和 `X-PaiCLI-API-Key` 都能访问；
   - 非 GET 返回 405；
   - Content-Type 符合 Prometheus 格式。
4. 记录宿主原生 Prometheus 的已支持路径：target 使用 `127.0.0.1:8080`。

#### 涉及文件

- `observability/grafana/paicli-workflow-dashboard.json`
- `observability/README.md`
- `src/test/java/com/paicli/runtime/api/RuntimeApiServerTest.java`

#### 验收

- Dashboard JSON 可解析；每条 PromQL 可在测试 Prometheus 中执行且无 Query Error。
- 注入成功和失败终态样本后，成功率与数据库终态计数一致且不超过 1。
- `/metrics` 认证和 Method 测试全通过。

### Phase 1：统一 Runtime 装配、配置和健康检查

预计：1.5～2.5 人日。

#### 修改项

1. 从 `Main` 抽取共享的 `RuntimeBootstrap`/`RuntimeComponents`：
   - LLM Client；
   - ToolRegistry、Policy、Snapshot/Side-Git；
   - Workflow Store、Engine、RuntimeService；
   - 可选 MCP/Browser；
   - 统一关闭顺序。
2. `serve --http` 启动时装配 Workflow Runtime，并在启动阶段执行恢复扫描。
3. 拆分“服务存活”和“能力可用”：
   - 无 LLM 时允许 Runtime 启动为 `DEGRADED`，`/metrics`、`/health/live` 和只读工作流查询仍可用；
   - 需要 LLM 的请求返回结构化 503，而不是整个进程退出；
   - 交互 CLI 是否继续保持无 Key 退出由产品策略决定，但必须与文档一致。
4. 增加配置项：
   - `PAICLI_RUNTIME_BIND_ADDRESS`，默认仍为 `127.0.0.1`；
   - 非 loopback 监听必须显式启用，并打印无 TLS 风险警告；
   - 统一配置优先级：显式 System Property → 环境变量 → 项目 `.env` → 用户 `.env` → `config.json` → 默认值。
5. 增加：
   - `GET /health/live`：进程、线程池、本地数据库；
   - `GET /health/ready`：按能力给出 `READY/DEGRADED/DOWN/DISABLED`；
   - `GET /v1/capabilities`：LLM、Embedding、MCP、Browser、Workflow、Side-Git 状态，错误信息脱敏；
   - `paicli doctor --json`：与 HTTP 健康模型复用同一检测器。

#### 健康判断

| 能力 | Ready 条件 |
|---|---|
| Core | Java 17、工作区 RealPath、SQLite 可读写、Side-Git 可初始化 |
| LLM | Provider/Model/Endpoint 配置有效；可选执行低成本探活 |
| Embedding | Endpoint 可达、模型存在、一次向量维度校验成功 |
| MCP | 每个 Server 独立报告 Disabled/Starting/Ready/Error 和工具数 |
| Browser | Chrome MCP Ready、必需工具存在、`list_pages` 实际成功 |

#### 涉及文件

- 新增 `runtime/RuntimeBootstrap.java`、`runtime/RuntimeComponents.java`
- 新增 `runtime/health/*`
- 调整 `cli/Main.java`、`runtime/api/RuntimeApiServer.java`
- 新增统一 `config/ConfigResolver.java`
- 同步 `.env.example`、`README.md`、`AGENTS.md`

#### 验收

- 无 LLM Key 时服务仍能返回 live、metrics、capabilities；LLM 请求明确返回 503。
- 无 Ollama/npx/Chrome 时，健康状态准确，Core 与可靠工作流只读查询不受影响。
- 默认只监听 loopback；配置非 loopback 时测试能从对应接口访问。
- `doctor --json` 不输出 Key、Authorization Header 或未脱敏异常。

### Phase 2：Workflow REST 与持久化异步调度

预计：3～5 人日。

#### REST MVP

```text
POST /v1/workflows
GET  /v1/workflows?status=&cursor=&limit=
GET  /v1/workflows/{runId}

POST /v1/workflows/{runId}/resume
POST /v1/workflows/{runId}/cancel

GET  /v1/workflows/{runId}/events?after_event_id=&limit=
GET  /v1/workflows/{runId}/steps/{stepId}/attempts/{attempt}/artifacts

POST /v1/approvals/{approvalId}/decisions
```

MVP 的 `POST /v1/workflows` 只接受：

- 服务端注册的 Workflow Template；或
- 已由服务端 Planner 生成并经人工审核冻结的 Plan ID。

普通远程客户端不能直接提交任意 Gate 命令、argv、超时或任意绝对 Workspace。否则 Artifact Gate 会变成远程命令执行入口。

#### 自然语言目标采用两阶段 Plan API

```text
POST /v1/workflow-plans
GET  /v1/workflow-plans/{planId}
POST /v1/workflow-plans/{planId}/decisions   # approve / revise / reject
POST /v1/workflows                           # 使用 approved plan_id 冻结并创建 run
```

不能直接把当前 `WorkflowPlanRunner` 放入 HTTP Handler，因为它依赖交互式 Review，并且会同步执行工作流。HTTP 路径必须先返回待审核 Plan，批准后再冻结 `WorkflowDefinition`。

#### 异步和恢复语义

1. 将 `createRun` 与 `resume` 分开；HTTP 在 Run 持久化成功后返回 `202 Accepted`。
2. 增加持久化 Dispatch/Operation 记录或等价的非终态 Run 扫描器。
3. 使用有界 Worker Pool，不复用当前无界 Cached Thread Pool。
4. 服务重启时：
   - 恢复过期的 RUNNING/VERIFYING Step；
   - 重新调度已持久化但尚未执行的 CREATED/RUNNING Run；
   - 保持 WAITING_APPROVAL 不自动越过人工审批。
5. Store/Service 增加：
   - Run 级单调事件游标；
   - Attempt 和 Artifact DTO；
   - 审批历史而不只是 Pending；
   - Gate reason、evidence fingerprint 和审批摘要。
6. SSE 支持 `Last-Event-ID` 和重连；如果首期只做分页轮询，不得标注为实时长连接 SSE。

#### 幂等、并发和安全

- `Idempotency-Key + request body hash`：同 Key 同 Body 返回同一 Run；同 Key 不同 Body 返回 409。
- 重复 resume/cancel/approval 安全；终态不得回退或复活。
- 审批请求必须匹配当前 Evidence Fingerprint，可用 `If-Match`；过期证据返回 409。
- Actor 来自认证主体，不相信请求 Body 自报 Actor。
- Project Root 使用 RealPath Allowlist 和符号链接围栏。
- 限制 Goal、Reason、Body、分页和 Artifact 响应大小。
- Artifact、Executor Result 和异常信息在出 API 前脱敏。
- 将权限拆成 `workflow:read/run/approve/cancel` 与 `metrics:read`，不再让 Prometheus 持有可审批的主 Key。

#### 涉及文件

- 新增 `runtime/api/workflow/*` DTO/Handler
- 新增 `workflow/runtime/WorkflowDispatcher.java`
- 扩展 `WorkflowRuntimeService`、`WorkflowStore`、`SqliteWorkflowStore`
- 新增 `V004__workflow_api_operations.sql`
- 重构 `RuntimeApiServer` 路由和认证模型
- 新增 API、并发、崩溃恢复和幂等测试

#### 验收

- 32 个并发 resume 同一 Run 不产生同一 Attempt 双执行，也不发生终态回退。
- approve/reject 竞态只有一个成功，另一方返回 409。
- cancel/finish 竞态不能让 CANCELED Run 复活。
- HTTP 返回 202 后立即杀进程，重启后 Run 能从 SQLite 继续执行。
- 队列满载返回 429/503，不继续无限创建线程。
- Event Cursor 单调，分页与重连无重复、无漏读。
- 越界 Workspace、过期 Fingerprint、自定义危险 Gate 命令全部被拒绝。

### Phase 3：Prometheus/Grafana 一键闭环

预计：1～2 人日。

#### 修改项

1. 增加 Docker/Provisioning：

```text
observability/
├── docker-compose.yml
├── prometheus.yml
├── secrets/README.md
├── rules/paicli-workflow-alerts.yml
└── grafana/
    ├── provisioning/
    │   ├── datasources/prometheus.yml
    │   └── dashboards/provider.yml
    └── dashboards/paicli-workflow-dashboard.json
```

2. 推荐提供两个明确拓扑：
   - 本机模式：CodeHarness 与 Prometheus 都在宿主机，抓取 `127.0.0.1`；
   - Compose 模式：CodeHarness、Prometheus、Grafana 位于同一容器网络，避免依赖 `host.docker.internal → loopback` 的平台特性。
3. Secret 使用只读挂载或 Docker Secret，不提交真实 Token，不写入镜像。
4. 增加告警：
   - TargetDown；
   - Workflow 终态失败率；
   - Workflow P95/P99；
   - Gate RETRY/MANUAL_APPROVAL 激增；
   - Recovery FAILED；
   - SQLite BUSY Retry；
   - LLM ERROR/TIMEOUT。
5. 为 Counter/Timer 增加必要的实例标签，但继续禁止 Run ID、Step ID、错误原文等高基数标签。

#### 验收

- `promtool check config` 和 `promtool check rules` 通过。
- `docker compose up -d` 后 Prometheus Targets 显示 CodeHarness `UP`，且不是只验证 DNS。
- Grafana Data Source Health 通过，Dashboard 自动出现，无手工导入和 Query Error。
- 执行一条真实 Workflow 后，提交数、终态数、Gate、LLM 和恢复指标按预期增长。
- 每条告警都有故障注入测试，能够进入 Pending/Firing 并在恢复后消退。

### Phase 4：外部依赖降级与离线演示能力

预计：2～4 人日。

#### LLM

- 启动时进行可选的 Endpoint/Model 探活，不再只根据 Key 选择 Provider。
- 如需 Failover，使用用户显式配置的 Provider Chain，并记录切换事件；禁止悄悄切换到成本、模型能力或数据边界不同的 Provider。
- 提供 Stub/Replay LLM 演示 Profile，让状态机、Gate、审批和恢复演示不依赖面试现场网络。

#### Embedding / RAG

- 复用统一 ConfigResolver，让 `.env.example` 中的 Embedding 配置真实生效。
- `hybridSearch` 在 Embedding 失败时继续 keyword-only，并在结果中标记 `degraded=true`。
- `/index` 使用临时表或临时数据库构建，全部成功后原子替换；失败保留旧索引。
- 增加向量维度、模型变化和旧索引兼容校验。

#### MCP / Browser

- 固定已验收的 `chrome-devtools-mcp` 版本，自动下载改成显式 Opt-in 或使用已缓存依赖。
- 修复 MCP 初始化失败时未挂载 Client/Transport 的资源关闭路径。
- MCP 配置错误按文件和 Server 给出可诊断状态；一个 Server 失败不能阻止其他合法 Server。
- Browser Ready 必须包含一次真实工具探测，不能只看 Session Mode 或 9222 端口。

#### 验收

- 无 Ollama 时 `read_file/glob_files/grep_code` 正常，`search_code` 返回关键词结果或明确降级信息，旧索引不被清空。
- 无 ripgrep 时 Java Fallback 通过同一 Golden Set。
- 无 npx 或单个 MCP 配置错误时，CLI 在 8 秒内可用，非 MCP 工具正常且无残留子进程。
- 阻断公网后，在本地 LLM、Embedding 和固定/缓存 MCP 条件下完成一条端到端工作流，才能对外宣称“支持全离线部署”。

## 4. 推荐交付顺序

| 优先级 | 交付 | 价值 |
|---|---|---|
| P0 | Phase 0 | 先保证指标名称、成功率和项目表述可信 |
| P0 | Phase 1 | 统一 Runtime，解决 Workflow 与 `/metrics` 进程割裂 |
| P0 | Phase 2 REST MVP | 让 Web/CI 能可靠创建、查询、恢复和审批 Workflow |
| P1 | Phase 3 | 形成可一键演示的观测闭环 |
| P1 | Phase 4 的 Embedding 原子索引与 MCP 资源关闭 | 修复数据丢失和进程泄漏风险 |
| P2 | 完整离线 Profile 与 Provider Failover | 提升演示和企业私有化能力 |

秋招演示版建议完成 Phase 0～3，预计 6～10 人日；包含完整依赖降级和故障注入的工程化版本预计 10～15 人日。估时不包含多租户、分布式数据库、OAuth、TLS 终止和 Kubernetes 部署。

## 5. 最终 Definition of Done

1. 同一个 `serve --http` 进程同时承载 Workflow REST、恢复 Worker 和 `/metrics`。
2. Workflow 从 Plan 审核、冻结、执行、Gate、审批、重试到恢复都可通过 REST 完成。
3. 所有写操作具备幂等、并发冲突和崩溃恢复测试。
4. `docker compose up` 后 Prometheus Target 为 UP，Grafana 自动出现 Dashboard 和告警。
5. 依赖缺失被准确报告为 DEGRADED/DOWN，不被包装成“已就绪”或“已自动降级”。
6. 1,000 Workflow 稳定性回归中：
   - 未验证步骤误完成数为 0；
   - 故障 Contract 拦截率为 100%；
   - 过期 Step 恢复到可重新调度状态的成功率为 100%；
   - REST 接入后的吞吐和 P95 相比同机、同模型、同负载基线回退不超过 10%。
7. 真实模型语义成功率与工作流状态成功率分开统计，不把历史 999/1,000 Oracle 数据冒充为修复后的复测结果。
