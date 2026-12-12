package com.onlinejudge.submission.api.dto;

import java.util.UUID;

import com.onlinejudge.common.domain.Language;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record SubmitRequest(
        @NotNull UUID problemId,
        @NotNull Language language,
        @NotBlank @Size(max = 65536) String code,
        UUID contestId) {
}
