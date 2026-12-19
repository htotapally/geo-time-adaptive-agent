package com.example.geotime.web;

import com.example.geotime.blackboard.model.BlackboardState;
import com.example.geotime.blackboard.store.BlackboardStateStore;
import com.example.geotime.security.CurrentUserProvider;
import com.example.geotime.security.UserContext;
import com.example.geotime.temporal.GeoTimeBlackboardWorkflow;
import com.example.geotime.temporal.TemporalWorkerConfig;
import io.temporal.api.enums.v1.WorkflowIdReusePolicy;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowOptions;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/blackboard")
public class BlackboardSessionController {

    public record BlackboardQueryRequest(String query, String sessionId) {}

    private final BlackboardStateStore stateStore;
    private final CurrentUserProvider currentUserProvider;
    private final WorkflowClient workflowClient;

    public BlackboardSessionController(
            BlackboardStateStore stateStore,
            CurrentUserProvider currentUserProvider,
            WorkflowClient workflowClient
    ) {
        this.stateStore = stateStore;
        this.currentUserProvider = currentUserProvider;
        this.workflowClient = workflowClient;
    }

    @PostMapping("/query")
    public ResponseEntity<BlackboardState> submitQuery(@RequestBody BlackboardQueryRequest request) {
        if (request == null || request.query() == null || request.query().isBlank()) {
            throw new IllegalArgumentException("Query must not be blank");
        }
        UserContext user = currentUserProvider.currentUser();
        String sessionId = (request.sessionId() != null && !request.sessionId().isBlank())
                ? request.sessionId().trim()
                : "bb-" + UUID.randomUUID();

        BlackboardState initial = stateStore.initialize(user.userId(), sessionId, request.query().trim());

        GeoTimeBlackboardWorkflow workflow = workflowClient.newWorkflowStub(
                GeoTimeBlackboardWorkflow.class,
                WorkflowOptions.newBuilder()
                        .setTaskQueue(TemporalWorkerConfig.TASK_QUEUE)
                        .setWorkflowId("geotime-" + sessionId)
                        .setWorkflowIdReusePolicy(WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_ALLOW_DUPLICATE_FAILED_ONLY)
                        .build()
        );
        WorkflowClient.start(workflow::runSession, user.userId(), sessionId, request.query().trim());

        return ResponseEntity.status(HttpStatus.ACCEPTED).body(initial);
    }

    @GetMapping("/sessions/{sessionId}")
    public ResponseEntity<BlackboardState> getSession(@PathVariable String sessionId) {
        UserContext user = currentUserProvider.currentUser();
        return stateStore.load(user.userId(), sessionId)
                .map(ResponseEntity::ok)
                .orElseThrow(() -> new IllegalArgumentException("Blackboard session not found: " + sessionId));
    }

    @PostMapping("/sessions/{sessionId}/disambiguate")
    public ResponseEntity<Map<String, String>> disambiguate(
            @PathVariable String sessionId,
            @RequestBody Map<String, Object> chosenLocation
    ) {
        GeoTimeBlackboardWorkflow stub = workflowClient.newWorkflowStub(
                GeoTimeBlackboardWorkflow.class, "geotime-" + sessionId);
        stub.selectDisambiguatedLocation(chosenLocation);
        return ResponseEntity.ok(Map.of("workflowId", "geotime-" + sessionId, "status", "SIGNALED"));
    }
}
