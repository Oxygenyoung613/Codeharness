# CodeHarness

> 面向代码理解与长任务执行的单机 Agent Runtime。

[![Java](https://img.shields.io/badge/Java-17%2B-ED8B00?logo=openjdk&logoColor=white)](https://openjdk.org/)
[![Build](https://img.shields.io/badge/build-Maven-C71A36?logo=apachemaven&logoColor=white)](https://maven.apache.org/)
[![State](https://img.shields.io/badge/state-SQLite-003B57?logo=sqlite&logoColor=white)](https://www.sqlite.org/)
[![Observability](https://img.shields.io/badge/metrics-Prometheus-E6522C?logo=prometheus&logoColor=white)](observability/README.md)

CodeHarness 将任务规划、并发调度、工具调用、状态持久化和结果校验整合在一个 Java Runtime 中，重点解决 Coding Agent 的三个工程问题：

- **复杂任务如何执行**：支持 ReAct、Plan-and-Execute、Planner-Worker-Reviewer 和依赖 DAG 调度。
- **长任务如何恢复**：步骤状态与迁移事件持久化到 SQLite，进程异常后可从步骤级断点继续。
- **结果如何可信**：文件 Diff、命令回执、测试报告和执行结果统一进入 Artifact Contract，由确定性 Gate 决定通过、重试或人工审批。

项目当前定位为**单机功能完整版**：CLI、可靠工作流、Runtime HTTP API、Side-Git、MCP、可观测性和故障恢复可以在同一台机器上闭环运行。

## 核心亮点

| 能力 | 实现 |
| --- | --- |
| Agent 执行 | ReAct、Plan-and-Execute、Multi-Agent、Planner-Worker-Reviewer |
| 任务调度 | 依赖 DAG、JUC 并发调度、失败传播、取消和重试 |
| 可靠工作流 | SQLite 步骤状态机、迁移事件、租约恢复、断点续跑 |
| 执行校验 | Artifact Contract、确定性 Gate、JSON Pointer 语义断言 |
| 代码理解 | `glob_files` / `grep_code` / `read_file`、JavaParser AST 分块、Embedding 辅助召回 |
| 工具生态 | MCP Client、Tool/Resource 动态发现、远程与 stdio Server |
| 安全控制 | PathGuard、CommandGuard、HITL、JSONL 审计、Side-Git 快照与回滚 |
| Runtime API | Workflow/Plan/Approval REST、幂等提交、SSE 事件、健康检查 |
| 可观测性 | Micrometer、Prometheus `/metrics`、Grafana Dashboard、告警规则 |
| 交互入口 | Inline TUI、斜杠命令、图片输入、微信 iLink 文本通道 |

## 架构

```mermaid
flowchart LR
    U["CLI / Runtime API / WeChat"] --> O["Agent Orchestrator"]
    O --> R["ReAct"]
    O --> P["Plan + DAG"]
    O --> M["Multi-Agent"]
    O --> W["Durable Workflow"]

    R --> T["Tool Registry"]
    P --> T
    M --> T
    W --> T

    T --> F["Files / Commands / LSP"]
    T --> C["Code Search / RAG"]
    T --> X["MCP / Browser / Web"]

    W --> S["SQLite State + Events"]
    W --> A["Artifact Contract"]
    A --> G["Deterministic Gate"]
    G -->|PASS| OK["Succeeded"]
    G -->|RETRY| RT["Retry Wait"]
    G -->|MANUAL| H["Human Approval"]

    T --> SG["Side-Git Snapshot"]
    O --> MM["Memory / Prompt / Context"]
    S --> PM["Micrometer / Prometheus"]
```

三类 Agent 执行模式和可靠工作流共享 `ToolRegistry`、`MemoryManager`、`SnapshotService` 与安全策略，避免每种模式形成互不兼容的孤立实现。

## 可靠工作流与 Artifact Gate

工作流步骤覆盖执行、验证、重试、人工审批和终态：

```mermaid
stateDiagram-v2
    [*] --> READY
    READY --> PREPARING
    PREPARING --> EXECUTING
    EXECUTING --> VERIFYING
    VERIFYING --> SUCCEEDED: Gate PASS
    VERIFYING --> RETRY_WAIT: Gate RETRY
    VERIFYING --> WAITING_APPROVAL: Gate MANUAL_APPROVAL
    RETRY_WAIT --> READY: retry due
    WAITING_APPROVAL --> READY: approve retry
    WAITING_APPROVAL --> SUCCEEDED: approve evidence
    WAITING_APPROVAL --> FAILED: reject
    PREPARING --> READY: lease recovery
    EXECUTING --> READY: lease recovery
    READY --> CANCELED
    SUCCEEDED --> [*]
    FAILED --> [*]
    CANCELED --> [*]
```

每次验证使用四类证据：

1. `SIDE_GIT_DIFF`：工作区文件变化和路径边界。
2. `COMMAND_RECEIPT`：命令、退出码、超时状态及结构化输出。
3. `TEST_REPORT`：JUnit XML 测试统计与失败用例。
4. `EXECUTION_RESULT`：步骤执行结果，并支持 RFC 6901 JSON Pointer 断言。

只有 Gate 返回 `PASS` 时步骤才能进入 `SUCCEEDED`。证据缺失、过期、哈希不匹配或断言失败会进入重试、人工审批或失败状态，避免“命令执行过”被错误等同于“任务已完成”。详细设计见 [工作流状态机文档](docs/workflow-state-machine.md)。

## 快速开始

### 环境要求

- JDK 17+
- Maven 3.9+
- 至少一个支持的 LLM API Key
- 可选：`ripgrep`，未安装时 `grep_code` 自动回退到 Java 扫描
- 可选：Ollama + `nomic-embed-text`，用于本地 Embedding/RAG
- 可选：Node.js/npm 与 Chrome，供 Chrome DevTools MCP 使用

### 1. 配置模型

```bash
cp .env.example .env
```

编辑 `.env`，至少填写一种模型配置：

```dotenv
# 示例：DeepSeek
DEEPSEEK_API_KEY=your_api_key_here
DEEPSEEK_MODEL=deepseek-v4-flash

# 或 GLM / StepFun / Kimi / FreeLLMAPI / Xfyun / Agnes
# GLM_API_KEY=your_api_key_here
# STEP_API_KEY=your_api_key_here
# KIMI_API_KEY=your_api_key_here
# FREELLMAPI_API_KEY=your_api_key_here
# XFYUN_MAAS_API_KEY=your_api_key_here
# AGNES_API_KEY=your_api_key_here
```

不要提交 `.env` 或真实密钥。

### 2. 编译与运行

```bash
# 默认跳过测试，生成可运行 JAR
mvn clean package

# 启动交互式 CLI
java -jar target/paicli-1.0-SNAPSHOT.jar
```

> `paicli-1.0-SNAPSHOT.jar`、`com.paicli`、`PAICLI_*` 和 `~/.paicli` 是为现有配置与数据保留的兼容标识；对外项目名称为 CodeHarness。

### 3. 常用命令

```text
/plan <任务>                     规划并执行依赖 DAG
/team <任务>                     启动 Multi-Agent 协作
/workflow run <目标>             创建、审核、冻结并执行可恢复工作流
/workflow list                   查看最近工作流
/workflow status <run_id>        查看步骤、Gate、重试和审批状态
/workflow resume <run_id>        从异常中断位置继续执行
/workflow cancel <run_id>        取消工作流
/snapshot                        查看 Side-Git 快照
/restore [offset]                恢复到指定的 pre-turn 快照
/mcp                             查看 MCP Server 状态
/index                           构建代码语义索引
/policy                          查看当前安全策略
/export                          导出当前会话
```

`/workflow approve`、`retry`、`reject` 等完整命令可在 CLI 输入 `/workflow help` 查看。

无需进入交互界面也可以执行能力诊断：

```bash
java -jar target/paicli-1.0-SNAPSHOT.jar doctor --json
```

## Runtime HTTP API

Runtime API 默认只监听 `127.0.0.1`，控制面与指标端点使用两套独立密钥：

```bash
export PAICLI_RUNTIME_API_KEY='replace-with-a-long-random-token'
export PAICLI_RUNTIME_METRICS_KEY='replace-with-a-different-read-only-token'

java -jar target/paicli-1.0-SNAPSHOT.jar serve --http --port 8080
```

Windows PowerShell：

```powershell
$env:PAICLI_RUNTIME_API_KEY = 'replace-with-a-long-random-token'
$env:PAICLI_RUNTIME_METRICS_KEY = 'replace-with-a-different-read-only-token'
java -jar target/paicli-1.0-SNAPSHOT.jar serve --http --port 8080
```

检查健康状态：

```bash
curl -H "Authorization: Bearer $PAICLI_RUNTIME_API_KEY" \
  http://127.0.0.1:8080/health/ready

curl -H "Authorization: Bearer $PAICLI_RUNTIME_API_KEY" \
  http://127.0.0.1:8080/v1/capabilities
```

幂等提交安全的服务端模板工作流：

```bash
curl -X POST http://127.0.0.1:8080/v1/workflows \
  -H "Authorization: Bearer $PAICLI_RUNTIME_API_KEY" \
  -H "Idempotency-Key: demo-001" \
  -H "Content-Type: application/json" \
  -d '{"template_id":"noop","goal":"runtime smoke test"}'
```

主要端点：

| Endpoint | 说明 |
| --- | --- |
| `GET /health/live` | 进程存活状态 |
| `GET /health/ready` | 本地核心依赖就绪状态 |
| `GET /v1/capabilities` | LLM、Embedding、MCP、Browser、Workflow 能力矩阵 |
| `POST/GET /v1/workflow-plans` | 创建、读取和审批冻结计划 |
| `POST/GET /v1/workflows` | 提交与查询工作流 |
| `POST /v1/workflows/{id}/resume` | 恢复工作流 |
| `POST /v1/workflows/{id}/cancel` | 取消工作流 |
| `GET /v1/workflows/{id}/events` | 游标分页或 SSE 状态事件 |
| `GET /v1/approvals` | 查询待审批项 |
| `POST /v1/approvals/{id}/decisions` | 审批、重试或拒绝 |
| `GET /metrics` | Prometheus 文本指标，仅接受 metrics key |

Runtime API 不接受客户端直接传入任意 workspace、命令 argv 或 Gate 规则；可执行内容必须来自服务端模板或已审批并冻结的计划。

## 可观测性

项目内置 Micrometer 指标，覆盖：

- 工作流提交、终态吞吐、成功率和执行时延；
- Gate 决策与 Artifact 校验失败；
- 恢复结果与 SQLite BUSY 重试；
- LLM 请求结果与耗时。

仓库提供 Prometheus、Grafana 和 CodeHarness 的 Compose 拓扑，以及自动 Provisioning 的 12 面板 Dashboard：

```bash
# 先按 observability/secrets/README.md 创建两个本地 secret 文件
docker compose -f observability/docker-compose.yml up --build -d
```

Dashboard 包含终态吞吐、成功率、P95/P99、LLM 错误率、Gate 决策、恢复失败和 SQLite 竞争等指标。部署说明见 [observability/README.md](observability/README.md)。

## 基准测试

以下结果来自 2026-08-09 的本地 Windows 历史基准，不代表生产 SLA：

| 场景 | 结果 |
| --- | --- |
| DeepSeek 全链路 | 16 并发、1,000 workflow、约 64 KiB 代码上下文 |
| 外部契约有效吞吐 | **3.55 workflow/s** |
| 端到端时延 | **P50 4.35s / P95 5.85s / P99 6.98s** |
| 工作流/Gate 状态 | 1,000/1,000 `SUCCEEDED` |
| 外部语义契约 | 999/1,000，历史 Gate 合约覆盖缺口已增加 `EXECUTION_RESULT` 断言修复 |
| Gate 故障注入 | 800/800 个预定义异常被确定性拦截 |
| 中断恢复 | 1,000/1,000 个过期步骤恢复到可重新调度状态 |

完整工作负载、数据边界与复现入口见：

- [基准测试说明](benchmarks/README.md)
- [2026-08 历史结果](benchmarks/results/benchmark-2026-08.md)

## 项目结构

```text
src/main/java/com/paicli/
├── agent/       ReAct、Plan-and-Execute、Multi-Agent
├── workflow/    状态机、SQLite Store、Artifact、Gate、恢复与审批
├── runtime/     HTTP API、健康检查、异步任务与 Workflow Dispatcher
├── tool/        文件、命令、代码搜索和统一 Tool Registry
├── snapshot/    Side-Git 快照、Diff 与回滚
├── policy/      PathGuard、CommandGuard 和审计
├── hitl/        人工审批策略与终端交互
├── mcp/         MCP Client、传输、Tool/Resource 动态发现
├── rag/         JavaParser 分块、向量存储与检索
├── memory/      短期记忆、长期记忆和上下文压缩
├── prompt/      分层 Prompt 组装
├── llm/         GLM、DeepSeek、StepFun、Kimi 等模型适配
├── browser/     Chrome DevTools 会话与敏感页面策略
├── render/      Inline、Plain 和 Lanterna Renderer
└── wechat/      微信 iLink 文本通道

observability/   Prometheus、Grafana、告警和 Docker Compose
benchmarks/      全链路与恢复基准入口
docs/            架构、功能阶段和手工验收文档
```

## 测试

```bash
# 常规快速回归
mvn test -Pquick

# 可靠工作流专项
mvn test -Dtest=WorkflowTransitionTest,WorkflowSchemaMigratorTest,SqliteWorkflowStoreTest,ArtifactContractTest,DeterministicGateTest,WorkflowMetricsTest,WorkflowRecoveryTest,WorkflowEndToEndTest -DskipTests=false

# TUI / Inline Renderer
mvn test -Pphase16-smoke

# 全量回归
mvn test -DskipTests=false
```

Windows 受限环境下，测试临时目录被固定到项目 `target/`，减少用户临时目录权限、CRLF 和路径分隔符差异造成的非业务失败。

## 安全模型

CodeHarness 是本地 Agent Runtime，不是容器或虚拟机沙箱。当前安全边界由以下机制共同组成：

- 路径围栏阻止文件工具逃逸项目根目录；
- 命令策略快速拒绝高风险命令；
- HITL 对高风险工具、浏览器写操作和回滚进行审批；
- Side-Git 保存独立快照，支持 Diff 审阅和恢复；
- JSONL 审计记录工具调用；
- Runtime API 默认仅监听 loopback，控制面和 `/metrics` 分权。

若将 Runtime 暴露到非本机地址，必须在 TLS 网关、防火墙和访问控制之后运行。

## 当前边界

- 单机模式完整；暂不支持多主机调度、分布式锁或共享 SQLite。
- 模型、远程 Embedding、浏览器和远程 MCP 仍依赖对应外部服务或密钥。
- MCP OAuth、sampling、Server 自动重启仍在后续计划中。
- 未提供容器/VM 级强隔离；需要执行不可信代码时应接入独立沙箱。
- 仓库尚未附带开源许可证；公开分发前请按实际用途补充 `LICENSE`。

## 文档导航

- [工作流状态机与 Artifact Gate](docs/workflow-state-machine.md)
- [Prometheus 与 Grafana 部署](observability/README.md)
- [Agent 能力参考](docs/agents-reference.md)
- [演进路线](ROADMAP.md)
- [开发协作说明](AGENTS.md)

---

如果这个项目对你有帮助，欢迎 Star、Fork，或通过 Issue 提交可复现的问题与改进建议。
