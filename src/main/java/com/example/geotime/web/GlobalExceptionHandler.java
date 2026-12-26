package com.example.geotime.web;

import com.example.geotime.blackboard.exception.InvalidBlackboardTransitionException;
import com.example.geotime.blackboard.exception.SessionExpiredException;
import io.temporal.client.WorkflowNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.net.URI;
import java.time.Instant;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(WorkflowNotFoundException.class)
    public ProblemDetail handleWorkflowNotFound(WorkflowNotFoundException ex) {
        log.warn("Temporal signal rejected — workflow already completed or not found: workflowId={}, runId={}",
                ex.getExecution().getWorkflowId(),
                ex.getExecution().getRunId());

        ProblemDetail problem = ProblemDetail.forStatusAndDetail(
                HttpStatus.CONFLICT,
                "The workflow for this session has already completed or is no longer accepting signals."
        );
        problem.setTitle("Workflow Signal Conflict");
        problem.setType(URI.create("urn:geotime:error:workflow-not-found"));
        problem.setProperty("workflowId", ex.getExecution().getWorkflowId());
        problem.setProperty("timestamp", Instant.now());
        return problem;
    }

    @ExceptionHandler(InvalidBlackboardTransitionException.class)
    public ProblemDetail handleInvalidTransition(InvalidBlackboardTransitionException ex) {
        log.warn("Rejected stale Blackboard transition: {}", ex.getMessage());

        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, ex.getMessage());
        problem.setTitle("Blackboard State Conflict");
        problem.setType(URI.create("urn:geotime:error:blackboard-state-conflict"));
        problem.setProperty("currentStatus", ex.getCurrentStatus());
        problem.setProperty("currentVersion", ex.getCurrentVersion());
        problem.setProperty("timestamp", Instant.now());
        return problem;
    }

    @ExceptionHandler(SessionExpiredException.class)
    public ProblemDetail handleSessionExpired(SessionExpiredException ex) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.GONE, ex.getMessage());
        problem.setTitle("Session Expired");
        problem.setType(URI.create("urn:geotime:error:session-expired"));
        problem.setProperty("timestamp", Instant.now());
        return problem;
    }
    
    @ExceptionHandler(com.example.geotime.blackboard.store.OptimisticLockConflictException.class)
    public ProblemDetail handleOptimisticLockConflict(
            com.example.geotime.blackboard.store.OptimisticLockConflictException ex) {
        log.warn("Redis Blackboard CAS conflict: {}", ex.getMessage());

        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, ex.getMessage());
        problem.setTitle("Concurrent State Modification");
        problem.setType(URI.create("urn:geotime:error:cas-conflict"));
        problem.setProperty("timestamp", Instant.now());
        return problem;
    }
    
}
