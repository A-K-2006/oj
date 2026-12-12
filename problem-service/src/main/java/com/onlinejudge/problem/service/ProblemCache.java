package com.onlinejudge.problem.service;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * Cache-aside: Redis failures degrade to DB reads, never to request failures.
 */
@Service
public class ProblemCache {

    private static final Logger log = LoggerFactory.getLogger(ProblemCache.class);
    private static final Duration TTL = Duration.ofMinutes(5);
    private static final String DETAIL_PREFIX = "problem:detail:";
    private static final String LIST_PREFIX = "problem:list:";

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;

    public ProblemCache(StringRedisTemplate redis, ObjectMapper mapper) {
        this.redis = redis;
        this.mapper = mapper;
    }

    public <T> T get(String key, Class<T> type) {
        try {
            String json = redis.opsForValue().get(key);
            return json == null ? null : mapper.readValue(json, type);
        } catch (Exception e) {
            log.warn("cache read failed for {}", key, e);
            return null;
        }
    }

    public <T> T get(String key, com.fasterxml.jackson.core.type.TypeReference<T> type) {
        try {
            String json = redis.opsForValue().get(key);
            return json == null ? null : mapper.readValue(json, type);
        } catch (Exception e) {
            log.warn("cache read failed for {}", key, e);
            return null;
        }
    }

    public void put(String key, Object value) {
        try {
            redis.opsForValue().set(key, mapper.writeValueAsString(value), TTL);
        } catch (Exception e) {
            log.warn("cache write failed for {}", key, e);
        }
    }

    public String detailKey(String slug) {
        return DETAIL_PREFIX + slug;
    }

    public String listKey(String difficulty, String tag, int page, int size) {
        return LIST_PREFIX + difficulty + ":" + tag + ":" + page + ":" + size;
    }

    public void evictProblem(String slug) {
        try {
            redis.delete(detailKey(slug));
            Set<String> keys = redis.execute((RedisCallback<Set<String>>) connection -> {
                Set<String> found = new HashSet<>();
                try (Cursor<byte[]> cursor = connection.keyCommands()
                        .scan(ScanOptions.scanOptions().match(LIST_PREFIX + "*").count(100).build())) {
                    while (cursor.hasNext()) {
                        found.add(new String(cursor.next(), StandardCharsets.UTF_8));
                    }
                }
                return found;
            });
            if (keys != null && !keys.isEmpty()) {
                redis.delete(keys);
            }
        } catch (Exception e) {
            log.warn("cache eviction failed for {}", slug, e);
        }
    }
}
