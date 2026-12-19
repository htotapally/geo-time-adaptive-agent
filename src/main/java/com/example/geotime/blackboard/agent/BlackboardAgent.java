package com.example.geotime.blackboard.agent;

import com.example.geotime.blackboard.model.BlackboardEvent;

public interface BlackboardAgent {
    String agentName();
    boolean supportsEventType(String eventType);
    void onEvent(BlackboardEvent event);
}
