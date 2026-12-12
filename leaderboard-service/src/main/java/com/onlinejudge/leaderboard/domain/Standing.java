package com.onlinejudge.leaderboard.domain;

import java.io.Serializable;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "standings")
@IdClass(Standing.StandingId.class)
public class Standing {

    @Id
    @Column(name = "contest_id")
    private UUID contestId;

    @Id
    @Column(name = "user_id")
    private UUID userId;

    @Column(nullable = false)
    private int solved;

    @Column(name = "penalty_minutes", nullable = false)
    private long penaltyMinutes;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "per_problem", nullable = false, columnDefinition = "jsonb")
    private Map<String, ProblemState> perProblem = new HashMap<>();

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public UUID getContestId() {
        return contestId;
    }

    public void setContestId(UUID contestId) {
        this.contestId = contestId;
    }

    public UUID getUserId() {
        return userId;
    }

    public void setUserId(UUID userId) {
        this.userId = userId;
    }

    public int getSolved() {
        return solved;
    }

    public void setSolved(int solved) {
        this.solved = solved;
    }

    public long getPenaltyMinutes() {
        return penaltyMinutes;
    }

    public void setPenaltyMinutes(long penaltyMinutes) {
        this.penaltyMinutes = penaltyMinutes;
    }

    public Map<String, ProblemState> getPerProblem() {
        return perProblem;
    }

    public void setPerProblem(Map<String, ProblemState> perProblem) {
        this.perProblem = perProblem;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }

    public record StandingId(UUID contestId, UUID userId) implements Serializable {
    }
}
