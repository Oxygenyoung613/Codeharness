package com.paicli.workflow.adapter;

import com.paicli.agent.PlanExecuteAgent;
import com.paicli.plan.ExecutionPlan;
import com.paicli.plan.Planner;
import com.paicli.workflow.runtime.WorkflowRuntimeService;
import com.paicli.workflow.store.WorkflowRows.WorkflowRunRow;

import java.io.IOException;

/** Reuses Planner review while replacing the monolithic executor with the durable engine. */
public final class WorkflowPlanRunner {
    private final Planner planner;
    private final PlanExecuteAgent.PlanReviewHandler reviewHandler;
    private final WorkflowDefinitionFactory definitions;
    private final WorkflowRuntimeService runtime;

    public WorkflowPlanRunner(Planner planner, PlanExecuteAgent.PlanReviewHandler reviewHandler,
                              WorkflowDefinitionFactory definitions, WorkflowRuntimeService runtime) {
        this.planner = planner;
        this.reviewHandler = reviewHandler;
        this.definitions = definitions;
        this.runtime = runtime;
    }

    public WorkflowRunRow run(String goal) throws IOException {
        ExecutionPlan plan = planner.createPlan(goal);
        while (true) {
            PlanExecuteAgent.PlanReviewDecision decision = reviewHandler.review(plan.getGoal(), plan);
            if (decision == null || decision.action() == PlanExecuteAgent.PlanReviewAction.EXECUTE) {
                return runtime.submitAndRun(definitions.fromPlan(plan));
            }
            if (decision.action() == PlanExecuteAgent.PlanReviewAction.CANCEL) {
                return null;
            }
            String feedback = decision.feedback() == null ? "" : decision.feedback().trim();
            if (feedback.isEmpty()) {
                return runtime.submitAndRun(definitions.fromPlan(plan));
            }
            plan = planner.createPlan(plan.getGoal() + "\n补充要求：" + feedback);
        }
    }
}
