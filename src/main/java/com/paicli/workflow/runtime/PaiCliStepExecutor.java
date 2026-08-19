package com.paicli.workflow.runtime;

import com.paicli.agent.Agent;
import com.paicli.workflow.model.StepAction;

import java.util.Map;

/** Executes a frozen workflow step through the shared CodeHarness agent and tool registry. */
public final class PaiCliStepExecutor implements StepExecutor {
    private final Agent agent;

    public PaiCliStepExecutor(Agent agent) {
        this.agent = agent;
    }

    @Override
    public StepExecutionOutcome execute(StepExecutionContext context) {
        StepAction action = context.step().action();
        if (action.type() == StepAction.ActionType.NOOP) {
            return StepExecutionOutcome.completed("No-op step");
        }
        if (action.type() == StepAction.ActionType.COMMAND) {
            throw new IllegalArgumentException("Workflow action commands must be expressed as Gate CommandSpec");
        }
        String prompt = """
                你正在执行一个已冻结、可恢复的工作流步骤。只执行当前步骤，不要自行跳到后续步骤。
                工作流目标：%s
                当前步骤：%s（%s）
                当前尝试：%d/%d
                前置步骤：%s
                步骤要求：%s
                完成后简要说明实际执行结果；步骤是否通过由 Artifact Gate 决定。
                """.formatted(context.workflow().goal(), context.step().name(), context.step().id(),
                context.attempt(), context.step().retry().maxAttempts(),
                context.step().dependsOn().isEmpty() ? "无" : String.join(", ", context.step().dependsOn()),
                action.prompt());
        String result = agent.run(prompt);
        return new StepExecutionOutcome(result, Map.of("executor", "paicli-agent"));
    }
}
