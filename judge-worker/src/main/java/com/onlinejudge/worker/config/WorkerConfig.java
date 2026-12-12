package com.onlinejudge.worker.config;

import com.onlinejudge.common.client.InternalSecretRequestInterceptor;
import com.onlinejudge.common.web.InternalProperties;
import com.onlinejudge.worker.storage.MinioProperties;
import io.minio.MinioClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class WorkerConfig {

    @Bean
    public InternalSecretRequestInterceptor internalSecretRequestInterceptor(InternalProperties properties) {
        return new InternalSecretRequestInterceptor(properties.secret());
    }

    @Bean
    public MinioClient minioClient(MinioProperties properties) {
        return MinioClient.builder()
                .endpoint(properties.endpoint())
                .credentials(properties.accessKey(), properties.secretKey())
                .build();
    }
}
