package com.example.geotime.temporal;

import com.example.geotime.blackboard.model.BlackboardState;
import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import io.temporal.workflow.TimerOptions;
import io.temporal.workflow.Workflow;

import java.time.Duration;
import java.util.Map;

public class GeoTimeBlackboardWorkflowImpl implements GeoTimeBlackboardWorkflow {

    private final BlackboardTemporalActivities initActivity = Workflow.newActivityStub(
            BlackboardTemporalActivities.class,
            ActivityOptions.newBuilder()
                    .setSummary("Initialize Blackboard & Emit Query Event")
                    .setStartToCloseTimeout(Duration.ofSeconds(30))
                    .setRetryOptions(RetryOptions.newBuilder()
                            .setInitialInterval(Duration.ofMillis(250))
                            .setMaximumAttempts(3)
                            .build())
                    .build()
    );

    private BlackboardState latestState;
    private Map<String, Object> disambiguatedLocation;

    @Override
    public BlackboardState runSession(String userId, String sessionId, String query) {
        Workflow.setCurrentDetails("Initializing Blackboard session `" + sessionId + "` for user `" + userId + "`");
        latestState = initActivity.initializeAndPublish(userId, sessionId, query, "");

        for (int poll = 0; poll < 40; poll++) {
            Workflow.newTimer(
                    Duration.ofMillis(250),
                    TimerOptions.newBuilder()
                            .setSummary("Await Blackboard Agents (poll #" + (poll + 1) + ")")
                            .build()
            ).get();

            BlackboardTemporalActivities pollActivity = Workflow.newActivityStub(
                    BlackboardTemporalActivities.class,
                    ActivityOptions.newBuilder()
                            .setSummary("Check Blackboard State (poll #" + (poll + 1) + ")")
                            .setStartToCloseTimeout(Duration.ofSeconds(15))
                            .build()
            );

            latestState = pollActivity.loadBlackboardState(userId, sessionId);
            if ("RESOLVED".equals(latestState.status())) {
                Workflow.setCurrentDetails("Resolved Blackboard session `" + sessionId + "` (v" + latestState.version() + ")");
                return latestState;
            }
            if ("NEEDS_DISAMBIGUATION".equals(latestState.status())) {
                Workflow.setCurrentDetails("Awaiting HITL city disambiguation for `" + sessionId + "`");
                boolean signaled = Workflow.await(Duration.ofMinutes(15), () -> disambiguatedLocation != null);
                if (!signaled) {
                    return latestState;
                }
                latestState = initActivity.applyDisambiguationSelection(userId, sessionId, disambiguatedLocation, "");
                disambiguatedLocation = null;
            }
        }
        return latestState;
    }

    @Override
    public void selectDisambiguatedLocation(Map<String, Object> chosenLocation) {
        this.disambiguatedLocation = chosenLocation;
    }

    @Override
    public BlackboardState getLatestState() {
        return latestState;
    }
}
