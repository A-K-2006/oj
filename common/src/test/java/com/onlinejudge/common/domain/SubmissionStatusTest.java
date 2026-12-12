package com.onlinejudge.common.domain;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SubmissionStatusTest {

    @Test
    void pendingAllowsRunningAndAllTerminals() {
        assertThat(SubmissionStatus.PENDING.allowsTransitionTo(SubmissionStatus.RUNNING)).isTrue();
        for (SubmissionStatus status : SubmissionStatus.values()) {
            if (status.isFinal()) {
                assertThat(SubmissionStatus.PENDING.allowsTransitionTo(status)).isTrue();
            }
        }
        assertThat(SubmissionStatus.PENDING.allowsTransitionTo(SubmissionStatus.PENDING)).isFalse();
    }

    @Test
    void runningAllowsOnlyTerminals() {
        for (SubmissionStatus status : SubmissionStatus.values()) {
            assertThat(SubmissionStatus.RUNNING.allowsTransitionTo(status)).isEqualTo(status.isFinal());
        }
    }

    @Test
    void terminalStatesAreFrozen() {
        for (SubmissionStatus terminal : SubmissionStatus.values()) {
            if (!terminal.isFinal()) {
                continue;
            }
            for (SubmissionStatus next : SubmissionStatus.values()) {
                assertThat(terminal.allowsTransitionTo(next)).isFalse();
            }
        }
    }

    @Test
    void finalFlagClassification() {
        assertThat(SubmissionStatus.PENDING.isFinal()).isFalse();
        assertThat(SubmissionStatus.RUNNING.isFinal()).isFalse();
        assertThat(SubmissionStatus.AC.isFinal()).isTrue();
        assertThat(SubmissionStatus.SYSTEM_ERROR.isFinal()).isTrue();
        assertThat(SubmissionStatus.REJECTED.isFinal()).isTrue();
    }
}
