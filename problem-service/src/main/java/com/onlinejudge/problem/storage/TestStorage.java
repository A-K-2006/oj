package com.onlinejudge.problem.storage;

import java.io.ByteArrayInputStream;

import io.minio.BucketExistsArgs;
import io.minio.GetObjectArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Component;

@Component
public class TestStorage {

    private final MinioClient client;
    private final MinioProperties properties;

    public TestStorage(MinioClient client, MinioProperties properties) {
        this.client = client;
        this.properties = properties;
    }

    @PostConstruct
    void ensureBucket() {
        try {
            boolean exists = client.bucketExists(BucketExistsArgs.builder().bucket(properties.bucket()).build());
            if (!exists) {
                client.makeBucket(MakeBucketArgs.builder().bucket(properties.bucket()).build());
            }
        } catch (Exception e) {
            throw new IllegalStateException("cannot reach MinIO at " + properties.endpoint(), e);
        }
    }

    public void put(String key, byte[] bytes) {
        try {
            client.putObject(PutObjectArgs.builder()
                    .bucket(properties.bucket())
                    .object(key)
                    .stream(new ByteArrayInputStream(bytes), bytes.length, -1)
                    .build());
        } catch (Exception e) {
            throw new IllegalStateException("MinIO upload failed for " + key, e);
        }
    }

    public byte[] get(String key) {
        try (var stream = client.getObject(GetObjectArgs.builder()
                .bucket(properties.bucket())
                .object(key)
                .build())) {
            return stream.readAllBytes();
        } catch (Exception e) {
            throw new IllegalStateException("MinIO download failed for " + key, e);
        }
    }
}
