package com.onlinejudge.contest.domain;

import java.io.Serializable;
import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;

@Entity
@Table(name = "contest_registrations")
@IdClass(ContestRegistration.RegistrationId.class)
public class ContestRegistration {

    @Id
    @Column(name = "contest_id")
    private UUID contestId;

    @Id
    @Column(name = "user_id")
    private UUID userId;

    @Column(name = "registered_at", nullable = false)
    private Instant registeredAt;

    public ContestRegistration() {
    }

    public ContestRegistration(UUID contestId, UUID userId) {
        this.contestId = contestId;
        this.userId = userId;
    }

    @PrePersist
    void onCreate() {
        registeredAt = Instant.now();
    }

    public UUID getContestId() {
        return contestId;
    }

    public UUID getUserId() {
        return userId;
    }

    public Instant getRegisteredAt() {
        return registeredAt;
    }

    public record RegistrationId(UUID contestId, UUID userId) implements Serializable {
    }
}
