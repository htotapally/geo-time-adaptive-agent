package com.example.geotime.temporal;

import io.temporal.workflow.QueryMethod;
import io.temporal.workflow.SignalMethod;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;

import java.util.Map;

import com.aiops.context.blackboard.model.BlackboardState;

@WorkflowInterface
public interface GeoTimeBlackboardWorkflow {

    @WorkflowMethod
    BlackboardState runSession(String userId, String sessionId, String query);

    @SignalMethod
    void selectDisambiguatedLocation(Map<String, Object> chosenLocation);

    @QueryMethod
    BlackboardState getLatestState();
}
