package com.onlinejudge.contest.repo;

import com.onlinejudge.contest.domain.ContestRegistration;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ContestRegistrationRepository
        extends JpaRepository<ContestRegistration, ContestRegistration.RegistrationId> {
}
