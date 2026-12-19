package com.example.geotime.temporal;

import com.example.geotime.blackboard.model.BlackboardState;
import io.temporal.activity.ActivityInterface;
import io.temporal.activity.ActivityMethod;

import java.util.Map;

@ActivityInterface
public interface BlackboardTemporalActivities {

    @ActivityMethod
    BlackboardState initializeAndPublish(String userId, String sessionId, String query, String traceparent);

    @ActivityMethod
    BlackboardState loadBlackboardState(String userId, String sessionId);

    @ActivityMethod
    BlackboardState applyDisambiguationSelection(String userId, String sessionId, Map<String, Object> chosenLocation, String traceparent);
}
