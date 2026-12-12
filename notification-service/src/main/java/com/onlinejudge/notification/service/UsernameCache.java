package com.onlinejudge.notification.service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.notification.client.UserLookupClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class UsernameCache {

    private static final Logger log = LoggerFactory.getLogger(UsernameCache.class);
    private static final long TTL_SECONDS = 60;

    private record Entry(String username, Instant expiresAt) {
    }

    private final UserLookupClient client;
    // usernames are mutable (PATCH /api/users/me), so entries expire
    private final Map<UUID, Entry> cache = new ConcurrentHashMap<>();

    public UsernameCache(UserLookupClient client) {
        this.client = client;
    }

    public Map<UUID, String> resolve(Collection<UUID> ids) {
        Instant now = Instant.now();
        Map<UUID, String> out = new HashMap<>();
        List<UUID> missing = new ArrayList<>();
        for (UUID id : ids) {
            Entry entry = cache.get(id);
            if (entry != null && entry.expiresAt().isAfter(now)) {
                out.put(id, entry.username());
            } else {
                missing.add(id);
            }
        }
        if (!missing.isEmpty()) {
            try {
                ApiResponse<List<UserLookupClient.UserLookupView>> response = client.lookup(missing);
                if (response != null && response.getData() != null) {
                    for (UserLookupClient.UserLookupView view : response.getData()) {
                        cache.put(view.id(), new Entry(view.username(), now.plusSeconds(TTL_SECONDS)));
                        out.put(view.id(), view.username());
                    }
                }
            } catch (Exception e) {
                log.warn("username lookup failed, falling back to placeholder", e);
            }
        }
        for (UUID id : ids) {
            out.putIfAbsent(id, "user-" + id.toString().substring(0, 8));
        }
        return out;
    }
}
