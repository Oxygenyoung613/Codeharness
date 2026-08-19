package com.paicli.cli;

import com.paicli.workflow.store.WorkflowRows.ApprovalRequestRow;
import com.paicli.workflow.store.WorkflowRows.StepRow;
import com.paicli.workflow.store.WorkflowRows.WorkflowRunRow;
import com.paicli.workflow.runtime.WorkflowRuntimeService;

import java.util.List;

final class WorkflowCommandHandler {
    private static final String ACTOR = "cli-user";
    private final WorkflowRuntimeService runtime;
    private final GoalRunner runner;

    WorkflowCommandHandler(WorkflowRuntimeService runtime, GoalRunner runner) {
        this.runtime = runtime;
        this.runner = runner;
    }

    String handle(String payload) throws Exception {
        String commandLine = payload == null || payload.isBlank() ? "list" : payload.trim();
        String[] parts = commandLine.split("\\s+", 3);
        String action = parts[0].toLowerCase();
        return switch (action) {
            case "run" -> run(argument(commandLine, "run", "请提供工作流目标：/workflow run <目标>"));
            case "list" -> formatList(runtime.list(20));
            case "status" -> formatStatus(runtime.get(required(parts, 1, "/workflow status <run_id>")));
            case "resume" -> formatStatus(runtime.resume(required(parts, 1, "/workflow resume <run_id>")));
            case "approve" -> formatStatus(runtime.approve(required(parts, 1, "/workflow approve <approval_id> [原因]"),
                    ACTOR, optional(parts, 2, "approved from CLI")));
            case "retry" -> formatStatus(runtime.retry(required(parts, 1, "/workflow retry <approval_id> [原因]"),
                    ACTOR, optional(parts, 2, "revision requested from CLI")));
            case "reject" -> formatStatus(runtime.reject(required(parts, 1, "/workflow reject <approval_id> [原因]"),
                    ACTOR, optional(parts, 2, "rejected from CLI")));
            case "cancel" -> formatStatus(runtime.cancel(required(parts, 1, "/workflow cancel <run_id>"),
                    ACTOR, optional(parts, 2, "canceled from CLI")));
            case "help" -> usage();
            default -> throw new IllegalArgumentException("未知 workflow 子命令：" + action + "\n" + usage());
        };
    }

    private String run(String goal) throws Exception {
        WorkflowRunRow run = runner.run(goal);
        return run == null ? "已取消本次工作流。" : formatStatus(run);
    }

    private String formatList(List<WorkflowRunRow> runs) {
        if (runs.isEmpty()) {
            return "暂无持久化工作流。使用 /workflow run <目标> 创建。";
        }
        StringBuilder result = new StringBuilder("持久化工作流：\n");
        for (WorkflowRunRow run : runs) {
            result.append("  ").append(run.id()).append("  ").append(run.status())
                    .append("  ").append(compact(run.goal(), 60)).append('\n');
        }
        return result.toString().stripTrailing();
    }

    private String formatStatus(WorkflowRunRow run) {
        List<StepRow> steps = runtime.steps(run.id());
        long succeeded = steps.stream().filter(step -> step.status().name().equals("SUCCEEDED")).count();
        StringBuilder result = new StringBuilder();
        result.append("工作流 ").append(run.id()).append('\n')
                .append("状态：").append(run.status()).append("  进度：")
                .append(succeeded).append('/').append(steps.size()).append('\n')
                .append("目标：").append(run.goal()).append('\n');
        for (StepRow step : steps) {
            result.append("  [").append(step.status()).append("] ").append(step.stepId())
                    .append("  attempt ").append(step.attempt()).append('/').append(step.maxAttempts())
                    .append("  ").append(compact(step.name(), 72)).append('\n');
            if (step.lastError() != null && !step.lastError().isBlank()) {
                result.append("      原因：").append(compact(step.lastError(), 120)).append('\n');
            }
        }
        List<ApprovalRequestRow> pending = runtime.pendingApprovals(run.id());
        for (ApprovalRequestRow approval : pending) {
            result.append("待审批：").append(approval.approvalId()).append("（步骤 ")
                    .append(approval.stepId()).append("，第 ").append(approval.attempt()).append(" 次）\n")
                    .append("  /workflow approve ").append(approval.approvalId()).append(" [原因]\n")
                    .append("  /workflow retry ").append(approval.approvalId()).append(" [修改要求]\n")
                    .append("  /workflow reject ").append(approval.approvalId()).append(" [原因]\n");
        }
        return result.toString().stripTrailing();
    }

    static String usage() {
        return """
                用法：
                  /workflow run <目标>
                  /workflow list
                  /workflow status <run_id>
                  /workflow resume <run_id>
                  /workflow approve|retry|reject <approval_id> [原因]
                  /workflow cancel <run_id> [原因]
                """.stripTrailing();
    }

    private static String argument(String line, String command, String usage) {
        String value = line.length() <= command.length() ? "" : line.substring(command.length()).trim();
        if (value.isBlank()) {
            throw new IllegalArgumentException(usage);
        }
        return value;
    }

    private static String required(String[] parts, int index, String usage) {
        if (parts.length <= index || parts[index].isBlank()) {
            throw new IllegalArgumentException(usage);
        }
        return parts[index];
    }

    private static String optional(String[] parts, int index, String fallback) {
        return parts.length > index && !parts[index].isBlank() ? parts[index] : fallback;
    }

    private static String compact(String value, int limit) {
        String normalized = value == null ? "" : value.replaceAll("\\s+", " ").trim();
        return normalized.length() <= limit ? normalized : normalized.substring(0, limit - 3) + "...";
    }

    @FunctionalInterface
    interface GoalRunner {
        WorkflowRunRow run(String goal) throws Exception;
    }
}
