package com.example.geotime.web;

import com.example.geotime.blackboard.agent.GeoResolverAgent;
import com.example.geotime.blackboard.bus.RedisStreamBlackboardBus;
import com.example.geotime.blackboard.model.BlackboardEvent;
import com.example.geotime.blackboard.model.BlackboardState;
import com.example.geotime.blackboard.store.BlackboardStateStore;
import com.example.geotime.security.CurrentUserProvider;
import com.example.geotime.security.UserContext;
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
    private final RedisStreamBlackboardBus streamBus;
    private final CurrentUserProvider currentUserProvider;

    public BlackboardSessionController(
            BlackboardStateStore stateStore,
            RedisStreamBlackboardBus streamBus,
            CurrentUserProvider currentUserProvider
    ) {
        this.stateStore = stateStore;
        this.streamBus = streamBus;
        this.currentUserProvider = currentUserProvider;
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
        streamBus.publish(BlackboardEvent.of(
                sessionId, user.userId(), GeoResolverAgent.EVENT_QUERY_RECEIVED,
                "BlackboardSessionController", "", Map.of("query", request.query().trim())
        ));
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(initial);
    }

    @GetMapping("/sessions/{sessionId}")
    public ResponseEntity<BlackboardState> getSession(@PathVariable String sessionId) {
        UserContext user = currentUserProvider.currentUser();
        return stateStore.load(user.userId(), sessionId)
                .map(ResponseEntity::ok)
                .orElseThrow(() -> new IllegalArgumentException("Blackboard session not found: " + sessionId));
    }
}
