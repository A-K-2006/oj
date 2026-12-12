package com.onlinejudge.common.domain;

public enum SubmissionStatus {
    PENDING, RUNNING, AC, WA, TLE, MLE, RE, CE, PE, SYSTEM_ERROR, REJECTED;

    public boolean isFinal() {
        return this != PENDING && this != RUNNING;
    }

    public boolean allowsTransitionTo(SubmissionStatus next) {
        if (isFinal()) {
            return false;
        }
        if (this == PENDING) {
            return next == RUNNING || next.isFinal();
        }
        return next.isFinal();
    }
}
