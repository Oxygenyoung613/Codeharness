# CodeHarness 秋招项目演示指南

这份文档面向代码评审和技术面试，目标是在 5～10 分钟内展示 CodeHarness 不只是“大模型 API
封装”，而是一套具有持久化、恢复、确定性验收和可观测能力的 Agent Runtime。

## 一句话定位

CodeHarness 使用 Java 17 实现 ReAct、Plan-and-Execute 与 Planner-Worker-Reviewer 执行模式，并以
SQLite 步骤状态机、Side-Git 快照、Artifact Contract 和确定性 Gate 为长任务提供断点续跑与
防错误完成能力。

## 可靠执行链路

```mermaid
flowchart LR
    U["用户目标"] --> P["Planner 冻结 DAG"]
    P --> S["JUC 调度就绪步骤"]
    S --> E["Agent 与工具执行"]
    E --> A["Artifact Contract"]
    A --> D["Side-Git Diff"]
    A --> C["命令回执"]
    A --> T["JUnit 报告"]
    A --> R["执行结果断言"]
    D --> G["Deterministic Gate"]
    C --> G
    T --> G
    R --> G
    G -->|"PASS"| OK["SUCCEEDED"]
    G -->|"RETRY"| RE["RETRY_WAIT"]
    G -->|"REVIEW"| H["WAITING_APPROVAL"]
    S <--> DB["SQLite 状态与迁移事件"]
    DB --> RC["异常恢复与断点续跑"]
```

## 五分钟演示

### 1. 运行可靠工作流专项测试

```bash
mvn test -Dtest=WorkflowTransitionTest,WorkflowSchemaMigratorTest,SqliteWorkflowStoreTest,ArtifactContractTest,DeterministicGateTest,WorkflowMetricsTest,WorkflowRecoveryTest,WorkflowEndToEndTest -DskipTests=false
```

重点展示：非法状态迁移被拒绝、Artifact 被篡改后哈希失效、Gate 缺证据时不会通过、进程中断后
从 SQLite 和 Side-Git 重建步骤证据。

### 2. 从 CLI 创建并恢复工作流

```text
/workflow run 修改一个 Java 文件并运行测试
/workflow status <run_id>
/workflow resume <run_id>
```

可以在步骤执行期间结束进程，再次启动后执行 `resume`。演示时同时查看步骤 attempt、Gate
fingerprint 和 transition event，而不只展示最终回答。

### 3. 展示 Gate 的负向路径

推荐演示以下任一场景：

- 删除本次测试生成的 JUnit XML，Gate 返回 `RETRY`；
- 修改策略允许范围外的文件，Gate 转入人工审批；
- 让执行摘要不满足结构化结果断言，Gate 拒绝进入 `SUCCEEDED`；
- 使用旧 attempt 的 Artifact，存储层拒绝接收。

## 已测基线

| 场景 | 负载 | 结果 |
|---|---:|---|
| DeepSeek V4 Flash 全链路 | 16 并发、1,000 workflow、约 64KB 代码上下文 | 3.55 workflow/s；P95 5.85s；P99 6.98s |
| 外部语义 Oracle | 1,000 workflow | 999 次完全匹配；1 次字符读取偏差暴露了语义证据缺口 |
| Gate 故障注入 | 1,000 workflow，其中 800 个异常 Contract | 800/800 被拦截；600 重试/失败、200 人工审批 |
| 中断恢复 | 16 个恢复 worker、1,000 个过期步骤 | 1,000/1,000 恢复；批量 RTO 232.85s |

完整负载定义、运行命令和原始口径见 [`../benchmarks/README.md`](../benchmarks/README.md) 与
[`../benchmarks/results/benchmark-2026-08.md`](../benchmarks/results/benchmark-2026-08.md)。

## 数据边界

- 全链路 1,000 样本在 281.11 秒内完成，因此这是千次批量并发测试，不表述为“10 分钟稳定性测试”。
- 结果来自单机 Windows、单一模型服务和合成代码负载，不等价于生产 SLA。
- SQLite 中 1,000 个历史样本均被旧 Gate 标记为 `SUCCEEDED`，外部 Oracle 发现其中 1 个结果
  token 错误；该案例用于驱动执行结果 Artifact 与结构化断言，而不是隐藏失败样本。
- 吞吐量受模型服务、网络、Side-Git、验证命令和 SQLite 单写者竞争共同影响，不能脱离负载定义横向比较。

## 面试时建议讲清楚的问题

1. 为什么状态和迁移事件必须在同一 SQLite 事务中提交？
2. 为什么 Agent 自述“完成”不能直接推进 `SUCCEEDED`？
3. 如何保证旧 attempt 的 Artifact 和人工审批不会污染新 attempt？
4. `RUNNING` 步骤中断后，哪些步骤可以安全重试，哪些必须重建 Diff 或转人工审批？
5. 16 并发时模型调用、Git 快照和 SQLite 写竞争分别如何影响 P95/P99？
