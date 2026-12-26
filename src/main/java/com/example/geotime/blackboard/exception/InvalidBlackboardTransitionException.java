package com.example.geotime.blackboard.exception;

public class InvalidBlackboardTransitionException extends RuntimeException {
    private final String currentStatus;
    private final long currentVersion;

    public InvalidBlackboardTransitionException(String message, String currentStatus, long currentVersion) {
        super(message);
        this.currentStatus = currentStatus;
        this.currentVersion = currentVersion;
    }

    public String getCurrentStatus() { return currentStatus; }
    public long getCurrentVersion() { return currentVersion; }
}
