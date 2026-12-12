package com.onlinejudge.notification.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "judge.sse")
public record SseProperties(long heartbeatMs, int maxEmittersPerUser, long contestGraceSeconds) {
}
