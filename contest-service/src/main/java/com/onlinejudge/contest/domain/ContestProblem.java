package com.onlinejudge.contest.domain;

import java.io.Serializable;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;

@Entity
@Table(name = "contest_problems")
@IdClass(ContestProblem.ContestProblemId.class)
public class ContestProblem {

    @Id
    @Column(name = "contest_id")
    private UUID contestId;

    @Id
    @Column(name = "problem_id")
    private UUID problemId;

    @Column(nullable = false)
    private String label;

    @Column(nullable = false)
    private int ordinal;

    public ContestProblem() {
    }

    public ContestProblem(UUID contestId, UUID problemId, String label, int ordinal) {
        this.contestId = contestId;
        this.problemId = problemId;
        this.label = label;
        this.ordinal = ordinal;
    }

    public UUID getContestId() {
        return contestId;
    }

    public UUID getProblemId() {
        return problemId;
    }

    public String getLabel() {
        return label;
    }

    public int getOrdinal() {
        return ordinal;
    }

    public record ContestProblemId(UUID contestId, UUID problemId) implements Serializable {
    }
}
