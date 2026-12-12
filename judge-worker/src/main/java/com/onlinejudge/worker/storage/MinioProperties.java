package com.onlinejudge.worker.storage;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "judge.minio")
public record MinioProperties(String endpoint, String accessKey, String secretKey, String bucket) {
}
