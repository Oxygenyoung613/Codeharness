package com.paicli.workflow.gate;

import java.util.List;

public record GateDecision(
        GateDecisionType type,
        List<GateReasonCode> reasonCodes,
        String summary,
        String fingerprint
) {
    public GateDecision {
        reasonCodes = reasonCodes == null ? List.of() : List.copyOf(reasonCodes);
        summary = summary == null ? "" : summary;
    }
}
