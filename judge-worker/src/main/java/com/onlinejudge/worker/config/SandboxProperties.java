package com.onlinejudge.worker.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "judge.sandbox")
public record SandboxProperties(
        String dockerHost,
        String seccompPath,
        int compileTimeoutS,
        int compileMemoryKb,
        double runCpus,
        long pidsLimit,
        int workTmpfsMb,
        int tmpTmpfsMb,
        long outputCapBytes,
        long startupGraceMs,
        boolean stopOnFirstFailure,
        int maxAttempts) {
}
