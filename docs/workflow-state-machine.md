# 可靠工作流状态机与 Artifact Gate

CodeHarness 的 `com.paicli.workflow` 包提供独立于现有 `ExecutionPlan` 和
`DurableTaskManager` 的可靠执行层，并已接入 `/workflow` CLI。现有 `/plan` 默认仍使用旧执行器，
避免静默改变重试/审批语义；设置 `PAICLI_DURABLE_PLAN=true` 或
`-Dpaicli.durable.plan=true` 后可显式切换到可靠引擎。

## CLI 接入

```text
/workflow run <目标>
/workflow list
/workflow status <run_id>
/workflow resume <run_id>
/workflow approve <approval_id> [原因]
/workflow retry <approval_id> [修改要求]
/workflow reject <approval_id> [原因]
/workflow cancel <run_id> [原因]
```

`/workflow run` 复用现有 Planner 与计划审阅交互，审阅通过后将 DAG 冻结到 SQLite，再逐步骤执行。
普通文件写入步骤要求非空 Side-Git Diff；敏感配置路径会转人工审批。无法由当前三类 Artifact
客观验证的只读或外部副作用步骤默认转人工审批，而不是直接完成。Maven 项目会自动追加最终验证
步骤，运行 `mvn test` 并要求本次命令产生的新鲜 Surefire/Failsafe JUnit XML 报告。

CLI 启动时会扫描并修复过期 lease、`RUNNING`、`VERIFYING`、`RETRY_WAIT` 等中断状态；使用
`/workflow resume <run_id>` 继续领取可执行步骤。审批后 CLI 会自动继续同一工作流。

## 核心保证

- 步骤覆盖 `PENDING`、`READY`、`PREPARING`、`RUNNING`、`VERIFYING`、
  `RETRY_WAIT`、`WAITING_APPROVAL`、`RECOVERING` 和三个终态。
- 当前状态与 append-only transition event 在同一个 SQLite 事务中提交，使用 `version`
  compare-and-set 防止并发推进。
- 同一 Store 实例通过公平写锁适配 SQLite 单写者模型；不同实例或进程发生 `SQLITE_BUSY` /
  `SQLITE_BUSY_SNAPSHOT` 时，对完整事务执行有界指数退避重试。
- `SUCCEEDED` 的存储层前置条件是当前 Gate fingerprint 已 `PASS`，或存在同 attempt、
  同 fingerprint 的持久化人工批准。Agent 文本不能直接完成步骤。
- 工作区写步骤使用串行 workspace lease；步骤 lease 和 workspace lease 都有 heartbeat。
- 遗留 `RUNNING` 工作区步骤先相对 pre-step commit 重建恢复 Diff，再执行验证；外部副作用
  无法证明时进入人工审批，不会静默重放。

## Artifact Contract

每项证据使用 `ArtifactEnvelope<T>`，包含 schema version、run/step/attempt、受信 producer、
创建时间和 canonical JSON SHA-256。Gate 只读取已持久化 Artifact：

- `SIDE_GIT_DIFF`：步骤级同步 pre/post Side-Git commit 的稳定文件 Diff。
- `COMMAND_RECEIPT`：通过 `ProcessBuilder(List<String>)` 执行，记录 exit code、超时、取消、
  stdout/stderr 有界预览及完整流哈希。
- `TEST_REPORT`：安全解析 Maven Surefire/Failsafe JUnit XML，只接受相对命令执行前新增或
  发生变化的报告，并绑定本次命令 Artifact ID。
- `EXECUTION_RESULT`：由工作流引擎把 `StepExecutionOutcome` 冻结为 JSON 并与当前 attempt
  绑定；`GatePolicy.executionResultAssertions` 可使用 RFC 6901 JSON Pointer 执行
  `EXISTS`、`VALUE_EQUALS` 或 `STRING_CONTAINS` 断言。

`DeterministicGate` 按固定顺序处理 Contract 缺失、越界 Diff、空 Diff、命令失败、报告缺失、
测试失败、执行结果断言失败和策略人工复核。相同 policy 与 Artifact hash 集合会产生相同
decision fingerprint。执行结果 Artifact 与步骤进入 `VERIFYING` 在同一 SQLite 事务中持久化，
避免异常中断留下“有执行摘要但没有语义证据”的窗口。

例如，要求 Agent 最终摘要必须包含一个确定性 token：

```java
GatePolicy policy = new GatePolicy(
        false, List.of("**"), List.of(), List.of(), false,
        OutOfScopeDiffDecision.MANUAL_APPROVAL, List.of(), false,
        List.of(ExecutionResultAssertion.stringContains(
                "verification-token", "/summary", expectedToken)));
```

## 最小接入

```java
Path project = Path.of("/absolute/project");
WorkflowStore store = SqliteWorkflowStore.openDefault(project);
SideGitManager sideGit = new SideGitManager(project);
StepExecutor executor = context -> {
    // 调用 CodeHarness 单步骤能力；返回值只是执行摘要，不是可信验证证据。
    return StepExecutionOutcome.completed("action finished");
};

store.createRun(definition);
WorkflowEngine engine = new WorkflowEngine(store, sideGit, executor);
engine.recoverAndResume(definition.id());
```

默认数据库位于 `~/.paicli/workflows/<project_hash>/workflow.db`，可通过
`PAICLI_WORKFLOW_DIR` 或 `-Dpaicli.workflow.dir` 覆盖。审批使用
`WorkflowApprovalService` 的 `approve`、`requestRevision`、`reject`；审批事务会再次校验
步骤状态、attempt 和 Gate fingerprint。

## 验证

```bash
mvn test -Dtest=WorkflowTransitionTest,WorkflowSchemaMigratorTest,SqliteWorkflowStoreTest,ArtifactContractTest,DeterministicGateTest,WorkflowMetricsTest -DskipTests=false
mvn test -Dtest=SideGitDiffArtifactCollectorTest,StructuredCommandRunnerTest,JunitXmlReportParserTest -DskipTests=false
mvn test -Dtest=WorkflowRecoveryTest,WorkflowEndToEndTest -DskipTests=false
```

## 可调参数

| 参数 | 默认值/位置 | 影响 |
|---|---|---|
| `RetryPolicy.maxAttempts` | 每步骤定义，最小 1 | 提高可恢复性，但会增加执行成本；外部副作用步骤不应靠盲目增加次数解决 |
| `RetryPolicy.backoffMillis` | 每步骤定义 | 控制瞬时故障退避，建议使用递增序列并加入上层调度抖动 |
| `CommandSpec.timeoutSeconds` | 默认 300 秒 | 验证命令最长执行时间 |
| `StructuredCommandRunner.previewBytes` | 默认 64 KiB | stdout/stderr 数据库预览上限；完整流仍计算 SHA-256 |
| step/workspace lease | 默认 30 秒 | worker 故障接管速度；过短会误判长步骤，过长会拉高恢复时间 |
| lease heartbeat | 默认 10 秒 | lease 新鲜度与 SQLite 写放大的折中 |
| SQLite `busy_timeout` | 5000 ms | 本机并发 worker 的锁等待时间 |
| SQLite `synchronous` | `FULL` | 当前优先元数据耐久性；只有压测证明必要时才考虑降为 `NORMAL` |
| `GatePolicy.allowedPathGlobs` | 每步骤定义 | 越严格，误归属修改越少，但人工审批率可能上升 |
| `requireDiff` / `requireTestReport` | 每步骤定义 | 提升完成证据强度；应按步骤类型配置，不能为追求通过率而关闭 |

## 建议评价指标

可靠工作流的首要指标不是吞吐，而是错误完成和错误重放必须为零：

| 指标 | 建议目标 | 数据来源 |
|---|---:|---|
| 无有效 Gate/审批却进入 `SUCCEEDED` 的比例 | `0%` | `workflow_steps` + `approval_requests` |
| 当前状态与最后 transition event 不一致比例 | `0%` | `workflow_steps` + `step_transition_events` |
| 已成功步骤在恢复后被再次执行的比例 | `0%` | `step_attempts` + transition events |
| 旧 attempt Artifact/审批被新 attempt 接受的比例 | `0%` | Artifact Contract、approval fingerprint 校验 |
| 相同 policy + Artifact 输入的 Gate 决策一致率 | `100%` | 重复 Gate 测试 |
| 被篡改 Artifact 的检出率 | `100%` | canonical JSON SHA-256 负向测试 |
| 首次 Gate 通过率 | 按任务建立基线 | `last_gate_decision`、attempt 数 |
| 平均/95 分位 attempt 数 | 越接近 1 越好 | `step_attempts` |
| 人工审批率 | 按风险分层观察 | `approval_requests` / 总步骤数 |
| 恢复时间 RTO | 本地证据重建通常应小于验证命令耗时 | `RECOVERING` 进入/离开事件时间 |
| SQLite transition p95 | 建议本机压测后设阈值 | transition event 时间与调用侧计时 |

当前自动化测试已经把前六项作为不变量或负向场景覆盖；吞吐、transition p95 和恢复 RTO
依赖实际项目规模与验证命令，不能只凭单元测试宣称提升百分比，应在目标仓库上持续采样。

## Micrometer / Prometheus 指标

可靠工作流、LLM 请求和 SQLite BUSY 退避已经接入进程级 Micrometer registry。使用 Runtime API
模式启动后，可通过带相同 API Key 的 `GET /metrics` 获取 Prometheus 文本：

```bash
curl -H "Authorization: Bearer $PAICLI_RUNTIME_API_KEY" http://127.0.0.1:8080/metrics
```

当前指标族：

| 指标 | 含义 |
|---|---|
| `paicli_workflow_total` | 已持久化创建的工作流数 |
| `paicli_workflow_success_total` | 成功终态工作流数 |
| `paicli_workflow_duration_seconds` | 工作流端到端耗时 Histogram |
| `paicli_gate_decisions_total` | 按 decision/reason 分类的 Gate 决策 |
| `paicli_artifact_validation_failures_total` | 按 Artifact 类型和原因分类的校验失败 |
| `paicli_workflow_recovery_total` | 恢复成功、跳过和失败计数 |
| `paicli_llm_duration_seconds` | 按 provider/model/outcome 分类的 LLM 延迟 Histogram |
| `paicli_sqlite_busy_retries_total` | SQLite BUSY 写事务重试次数 |

指标标签不包含 run ID、step ID、Artifact ID 或异常文本，避免高基数污染。P95/P99 应由
Prometheus Histogram 在选定时间窗口内计算，而不是在进程内保存无限明细。
