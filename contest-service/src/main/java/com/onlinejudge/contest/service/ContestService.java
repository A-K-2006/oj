package com.onlinejudge.contest.service;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.common.client.InternalProblemMetadata;
import com.onlinejudge.common.exception.BadRequestException;
import com.onlinejudge.common.exception.ConflictException;
import com.onlinejudge.common.exception.NotFoundException;
import com.onlinejudge.common.exception.ServiceUnavailableException;
import com.onlinejudge.common.security.AuthContext;
import com.onlinejudge.common.security.AuthContextHolder;
import com.onlinejudge.common.security.Role;
import com.onlinejudge.contest.api.dto.ContestDetail;
import com.onlinejudge.contest.api.dto.ContestTimingResponse;
import com.onlinejudge.contest.api.dto.ContestView;
import com.onlinejudge.contest.api.dto.CreateContestRequest;
import com.onlinejudge.contest.client.ProblemClient;
import com.onlinejudge.contest.domain.Contest;
import com.onlinejudge.contest.domain.ContestProblem;
import com.onlinejudge.contest.domain.ContestRegistration;
import com.onlinejudge.contest.domain.ContestStatus;
import com.onlinejudge.contest.repo.ContestProblemRepository;
import com.onlinejudge.contest.repo.ContestRegistrationRepository;
import com.onlinejudge.contest.repo.ContestRepository;
import feign.FeignException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ContestService {

    private final ContestRepository contests;
    private final ContestRegistrationRepository registrations;
    private final ContestProblemRepository problems;
    private final ProblemClient problemClient;

    public ContestService(ContestRepository contests, ContestRegistrationRepository registrations,
                          ContestProblemRepository problems, ProblemClient problemClient) {
        this.contests = contests;
        this.registrations = registrations;
        this.problems = problems;
        this.problemClient = problemClient;
    }

    @Transactional
    public ContestView create(CreateContestRequest request) {
        if (!request.endTime().isAfter(request.startTime())) {
            throw new BadRequestException("endTime must be after startTime");
        }
        if (new HashSet<>(request.problemIds()).size() != request.problemIds().size()) {
            throw new BadRequestException("duplicate problemIds");
        }
        for (UUID problemId : request.problemIds()) {
            validateProblem(problemId);
        }
        Contest contest = new Contest();
        contest.setName(request.name());
        contest.setStartTime(request.startTime());
        contest.setEndTime(request.endTime());
        contest.setFreezeMinutes(request.freezeMinutes() == null ? 0 : request.freezeMinutes());
        contest.setStatus(contest.derivedStatus(Instant.now()));
        contests.save(contest);
        for (int i = 0; i < request.problemIds().size(); i++) {
            problems.save(new ContestProblem(contest.getId(), request.problemIds().get(i),
                    String.valueOf((char) ('A' + i)), i));
        }
        return toView(contest);
    }

    @Transactional
    public List<ContestView> list() {
        Instant now = Instant.now();
        return contests.findAll().stream()
                .map(contest -> toView(syncStatus(contest, now)))
                .toList();
    }

    @Transactional
    public ContestDetail detail(UUID id) {
        Contest contest = require(id);
        Instant now = Instant.now();
        syncStatus(contest, now);
        AuthContext auth = AuthContextHolder.get();
        boolean registered = auth != null
                && registrations.existsById(new ContestRegistration.RegistrationId(id, auth.userId()));
        boolean admin = auth != null && auth.role() == Role.ADMIN;
        boolean visible = !now.isBefore(contest.getStartTime()) || registered || admin;
        List<ContestDetail.ProblemView> views = problems.findByContestIdOrderByOrdinalAsc(id).stream()
                .map(p -> new ContestDetail.ProblemView(p.getLabel(), p.getOrdinal(),
                        visible ? p.getProblemId() : null))
                .toList();
        return new ContestDetail(contest.getId(), contest.getName(), contest.getStartTime(),
                contest.getEndTime(), contest.getFreezeMinutes(), contest.getStatus().name(), views);
    }

    @Transactional
    public void register(UUID contestId, UUID userId) {
        Contest contest = require(contestId);
        if (contest.derivedStatus(Instant.now()) == ContestStatus.FINISHED) {
            throw new ConflictException("contest has finished");
        }
        ContestRegistration.RegistrationId key = new ContestRegistration.RegistrationId(contestId, userId);
        if (!registrations.existsById(key)) {
            try {
                registrations.save(new ContestRegistration(contestId, userId));
            } catch (DataIntegrityViolationException race) {
                // concurrent registration for the same key: idempotent by contract
            }
        }
    }

    @Transactional(readOnly = true)
    public ContestTimingResponse timing(UUID id) {
        Contest contest = require(id);
        return new ContestTimingResponse(contest.getStartTime(), contest.getEndTime(),
                contest.getFreezeMinutes(), contest.derivedStatus(Instant.now()).name());
    }

    private Contest require(UUID id) {
        return contests.findById(id).orElseThrow(() -> new NotFoundException("contest not found"));
    }

    private Contest syncStatus(Contest contest, Instant now) {
        ContestStatus derived = contest.derivedStatus(now);
        if (contest.getStatus() != derived) {
            contest.setStatus(derived);
        }
        return contest;
    }

    private void validateProblem(UUID problemId) {
        ApiResponse<InternalProblemMetadata> response;
        try {
            response = problemClient.problem(problemId);
        } catch (FeignException e) {
            throw new ServiceUnavailableException("problem-service unavailable");
        }
        if (response == null || response.getData() == null) {
            throw new BadRequestException("problem not found: " + problemId);
        }
        if (!response.getData().published()) {
            throw new BadRequestException("problem not published: " + problemId);
        }
    }

    private ContestView toView(Contest contest) {
        return new ContestView(contest.getId(), contest.getName(), contest.getStartTime(),
                contest.getEndTime(), contest.getFreezeMinutes(), contest.getStatus().name());
    }
}
