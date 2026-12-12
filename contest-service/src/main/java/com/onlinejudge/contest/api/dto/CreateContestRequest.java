package com.onlinejudge.contest.api.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record CreateContestRequest(
        @NotBlank @Size(max = 200) String name,
        @NotNull Instant startTime,
        @NotNull Instant endTime,
        @Min(0) Integer freezeMinutes,
        @NotEmpty @Size(max = 26) List<@NotNull UUID> problemIds) {
}
