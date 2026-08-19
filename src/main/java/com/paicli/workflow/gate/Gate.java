package com.paicli.workflow.gate;

import com.paicli.workflow.artifact.ArtifactEnvelope;

import java.util.List;

public interface Gate {
    GateDecision evaluate(GatePolicy policy, List<ArtifactEnvelope<?>> artifacts);
}
