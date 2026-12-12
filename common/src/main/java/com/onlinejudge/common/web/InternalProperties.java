package com.onlinejudge.common.web;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "judge.internal")
public record InternalProperties(String secret) {
}
