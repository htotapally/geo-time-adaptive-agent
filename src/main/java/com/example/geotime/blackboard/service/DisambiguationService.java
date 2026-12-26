package com.example.geotime.blackboard.service;

import com.example.geotime.blackboard.exception.InvalidBlackboardTransitionException;
import com.example.geotime.blackboard.exception.SessionExpiredException;
import com.example.geotime.blackboard.model.BlackboardState;
import com.example.geotime.blackboard.repository.BlackboardRepository;
import com.example.geotime.temporal.GeoTimeBlackboardWorkflow;
import io.temporal.client.WorkflowClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Map;

@Service
public class DisambiguationService {

    private static final Logger log = LoggerFactory.getLogger(DisambiguationService.class);
    private static final String STATUS_NEEDS_DISAMBIGUATION = "NEEDS_DISAMBIGUATION";

    private final BlackboardRepository blackboardRepository;
    private final WorkflowClient workflowClient;

    public DisambiguationService(BlackboardRepository blackboardRepository, WorkflowClient workflowClient) {
        this.blackboardRepository = blackboardRepository;
        this.workflowClient = workflowClient;
    }

    public String disambiguate(String userId, String sessionId, Map<String, Object> chosenLocation) {
        // 1. Load current Redis working memory via Repository (returns 410 Gone if TTL expired)
        BlackboardState state = blackboardRepository.findByUserAndSession(userId, sessionId)
                .orElseThrow(() -> new SessionExpiredException(
                        "Blackboard session not found or expired for tenant: " + sessionId
                ));

        // 2. Proactive state-machine guard (returns 409 Conflict if already resolved or not awaiting disambiguation)
        if (!STATUS_NEEDS_DISAMBIGUATION.equals(state.status())) {
            throw new InvalidBlackboardTransitionException(
                    "Session '" + sessionId + "' is in state " + state.status() + " and cannot be disambiguated.",
                    state.status(),
                    state.version()
            );
        }

        // 3. Resolve exact workflowId from slots (matching BlackboardSessionController.submitQuery)
        String wfId = String.valueOf(state.slots().getOrDefault("workflowId", "geotime-" + sessionId + "-v1"));
        log.info("Signaling GeoTimeBlackboardWorkflow '{}' for session '{}'", wfId, sessionId);

        // 4. Signal Temporal (if workflow already closed/completed, WorkflowNotFoundException -> 409 Conflict)
        GeoTimeBlackboardWorkflow stub = workflowClient.newWorkflowStub(GeoTimeBlackboardWorkflow.class, wfId);
        stub.selectDisambiguatedLocation(chosenLocation);

        return wfId;
    }
}
