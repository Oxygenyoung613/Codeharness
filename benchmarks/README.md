# CodeHarness 工作流基准测试

本目录固化两组不进入生产构建的基准程序，用于复现可靠工作流的端到端性能、Artifact Gate 故障注入和中断步骤恢复能力。历史结果见 [`results/benchmark-2026-08.md`](results/benchmark-2026-08.md)。

| 程序 | 覆盖链路 | 是否访问模型 |
| --- | --- | --- |
| `AgentFullChainBenchmark.java` | DeepSeek → Agent → `read_file` → Side-Git → SQLite 状态机 → 命令回执/JUnit 报告 → Artifact Gate → 外部 token Oracle | 是 |
| `WorkflowResilienceBenchmark.java` | 5 类 Artifact Contract 故障注入，以及过期租约步骤的并发恢复 | 否 |

## 前置条件

- 在项目根目录执行命令。
- Java 17 或更高版本、Maven 3.9+。
- 全链路基准目前使用 PowerShell 生成 JUnit XML，因此该程序的固化版本面向 Windows；韧性基准不依赖该命令。
- 全链路基准从进程环境读取 `DEEPSEEK_API_KEY`，源码、参数和输出都不接收或打印密钥。请通过本机环境或 CI Secret 注入，禁止把真实密钥写进命令、源码、`.env` 或结果文件。
- `deepseek-v4-flash` 是历史测试使用的模型标识。远端模型版本、限流、网络和缓存状态会影响复测结果。

## 编译

基准源码故意不加入 `pom.xml` 的生产 source set。以下 PowerShell 命令先编译项目，再生成依赖 classpath，最后单独编译两个入口：

```powershell
mvn -q -DskipTests package
mvn -q dependency:build-classpath "-Dmdep.outputFile=target/benchmark-classpath.txt"

$dependencyCp = (Get-Content -Raw target/benchmark-classpath.txt).Trim()
$compileCp = "target/classes;$dependencyCp"
New-Item -ItemType Directory -Force target/benchmark-classes | Out-Null
javac -encoding UTF-8 -cp $compileCp -d target/benchmark-classes `
  benchmarks/AgentFullChainBenchmark.java `
  benchmarks/WorkflowResilienceBenchmark.java

$benchmarkCp = "target/benchmark-classes;target/classes;$dependencyCp"
```

## 运行全链路基准

先用小样本确认模型、工具调用和 Gate 可用：

```powershell
if ([string]::IsNullOrWhiteSpace($env:DEEPSEEK_API_KEY)) {
  throw "请先通过本机环境或 CI Secret 设置 DEEPSEEK_API_KEY"
}

java -cp $benchmarkCp AgentFullChainBenchmark "1,2,4" 4
```

参数一是逗号分隔的并发级别，参数二是每个级别的工作流数。复现历史千次样本：

```powershell
java -cp $benchmarkCp AgentFullChainBenchmark "16" 1000
```

一次工作流会：

1. 创建独立工作区和约 64 KiB、600 个方法的 `LargeContext.java`，只在文件末尾写入随机 token。
2. 要求 Agent 不带 `offset/limit` 调用一次 `read_file` 并返回 token；每个工作流至少包含两次 LLM 调用。
3. 创建 Side-Git 快照，通过 SQLite 持久化步骤和迁移事件。
4. 执行一个结构化 PowerShell 校验命令，生成并解析新鲜 JUnit XML。
5. 将执行结果冻结为第四类 Artifact，由确定性 Gate 同时校验 Side-Git Diff、命令回执、测试报告和摘要中的随机 token。
6. 在 Gate 之后再次以源文件 token 对照 Agent 回执，作为与 Gate 独立的外部 Oracle。

`FULL_CHAIN` 输出中的 `successes` 同时要求 Gate 内的执行结果断言和外部 token Oracle 通过、恰好 4 个 Artifact、6 条迁移事件且至少 2 次 LLM 调用。4 个 Artifact 分别是执行结果、Side-Git Diff、命令回执和测试报告；`throughput` 按成功数除以本轮 wall-clock 时间计算。

结果写入 `target/agent-full-chain-<timestamp>/`。其中 `workflow.db` 可用于审计，工作区和数据库均是可删除的压测产物，不应提交。

> 千次运行会消耗大量付费 Token。历史样本产生约 2,537 万输入 Token；请先确认账户预算和服务限额。

## 运行 Gate 与恢复基准

```powershell
java -cp $benchmarkCp WorkflowResilienceBenchmark 16 1000
```

参数依次为并发数和工作流数。故障场景按相同比例循环：

| 场景 | 期望结果 |
| --- | --- |
| 合法 Diff、命令成功、测试通过 | `PASS` |
| 缺失命令回执和测试报告 | `RETRY` |
| 命令退出码非零 | `RETRY` |
| JUnit 报告包含失败用例 | `RETRY` |
| Diff 超出 `src/**` 范围 | `MANUAL_APPROVAL` |

恢复阶段先创建租约已过期、状态为 `PREPARING` 的步骤，再让多个恢复线程竞争执行 `recoverAll()`。这里的“恢复成功”特指步骤被幂等恢复为可重新调度的 `READY`，不代表后续业务步骤已经执行到 `SUCCEEDED`。

结果写入 `target/workflow-resilience-<timestamp>/`，包含 `gate.db` 和 `recovery.db`。

## 指标口径与边界

- `e2e_pXX`：从单工作流准备开始，到 Gate 和外部 Oracle 完成的延迟，包含模型、工具、Side-Git、命令和 SQLite。
- `llm_pXX`：每个工作流所有 LLM 调用耗时之和的分位数，不等同于单次请求延迟。
- `interception_rate`：预先定义的异常样本中，未被判为 `PASS` 且未进入 `SUCCEEDED` 的比例。
- `recovery_rate`：过期租约步骤最终回到 `READY` 的比例。
- 分位数采用 nearest-rank 算法；小样本分位数只用于冒烟校准，不应解释为稳定 SLA。
- 结果是指定机器、指定模型和指定合成负载的实验值，不代表通用生产吞吐或可用性承诺。
- 2026-08-09 的历史版本只校验 Diff、命令回执和测试报告，千次测试额外发现一次最终文本 token 漏读。当前版本已增加 `EXECUTION_RESULT` Artifact 与 JSON Pointer 断言；历史结果仍按当时实现保留，不回填为新版本数据。
