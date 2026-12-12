package com.onlinejudge.contest.service;

import java.time.Instant;
import java.util.UUID;

import com.onlinejudge.contest.domain.Contest;
import com.onlinejudge.contest.domain.ContestRegistration;
import com.onlinejudge.contest.domain.ContestStatus;
import com.onlinejudge.contest.repo.ContestRegistrationRepository;
import com.onlinejudge.contest.repo.ContestRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ContestWindowService {

    private final ContestRepository contests;
    private final ContestRegistrationRepository registrations;

    public ContestWindowService(ContestRepository contests, ContestRegistrationRepository registrations) {
        this.contests = contests;
        this.registrations = registrations;
    }

    @Transactional(readOnly = true)
    public boolean allowed(UUID contestId, UUID userId) {
        Contest contest = contests.findById(contestId).orElse(null);
        if (contest == null || contest.derivedStatus(Instant.now()) != ContestStatus.RUNNING) {
            return false;
        }
        return registrations.existsById(new ContestRegistration.RegistrationId(contestId, userId));
    }
}
