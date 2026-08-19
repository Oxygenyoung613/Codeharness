package com.paicli.workflow.model;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public record WorkflowDefinition(String id, String goal, String projectRoot, List<StepDefinition> steps) {
    public WorkflowDefinition {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("workflow id cannot be blank");
        }
        if (goal == null || goal.isBlank()) {
            throw new IllegalArgumentException("workflow goal cannot be blank");
        }
        if (projectRoot == null || projectRoot.isBlank()) {
            throw new IllegalArgumentException("projectRoot cannot be blank");
        }
        projectRoot = Path.of(projectRoot).toAbsolutePath().normalize().toString();
        steps = steps == null ? List.of() : List.copyOf(steps);
        validateGraph(steps);
    }

    private static void validateGraph(List<StepDefinition> steps) {
        Set<String> ids = new HashSet<>();
        for (StepDefinition step : steps) {
            if (!ids.add(step.id())) {
                throw new IllegalArgumentException("duplicate step id: " + step.id());
            }
        }
        for (StepDefinition step : steps) {
            for (String dependency : step.dependsOn()) {
                if (!ids.contains(dependency)) {
                    throw new IllegalArgumentException("unknown dependency " + dependency + " for step " + step.id());
                }
                if (dependency.equals(step.id())) {
                    throw new IllegalArgumentException("step cannot depend on itself: " + step.id());
                }
            }
        }
        Set<String> visiting = new HashSet<>();
        Set<String> visited = new HashSet<>();
        for (StepDefinition step : steps) {
            visit(step.id(), steps, visiting, visited);
        }
    }

    private static void visit(String id, List<StepDefinition> steps, Set<String> visiting, Set<String> visited) {
        if (visited.contains(id)) {
            return;
        }
        if (!visiting.add(id)) {
            throw new IllegalArgumentException("workflow contains a dependency cycle at step: " + id);
        }
        StepDefinition step = steps.stream().filter(candidate -> candidate.id().equals(id)).findFirst().orElseThrow();
        for (String dependency : step.dependsOn()) {
            visit(dependency, steps, visiting, visited);
        }
        visiting.remove(id);
        visited.add(id);
    }
}
