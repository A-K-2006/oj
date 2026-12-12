package com.onlinejudge.worker.storage;

import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import org.springframework.stereotype.Component;

@Component
public class TestSetStorage {

    private final MinioClient client;
    private final MinioProperties properties;

    public TestSetStorage(MinioClient client, MinioProperties properties) {
        this.client = client;
        this.properties = properties;
    }

    public byte[] get(String key) throws Exception {
        try (var stream = client.getObject(GetObjectArgs.builder()
                .bucket(properties.bucket()).object(key).build())) {
            return stream.readAllBytes();
        }
    }
}
