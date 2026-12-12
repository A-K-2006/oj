package com.onlinejudge.user.service;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import com.onlinejudge.user.domain.TokenPurpose;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * Dev-only stand-in for email delivery (ADR-14): the token flow is real, the transport
 * is a log line plus an in-memory mailbox exposed by /api/dev/tokens. Never active in prod.
 */
@Component
@Profile("dev")
public class DevMailbox {

    private static final Logger log = LoggerFactory.getLogger(DevMailbox.class);

    private final Map<String, String> mailbox = new ConcurrentHashMap<>();

    public void deliver(String email, TokenPurpose purpose, String token) {
        mailbox.put(key(email, purpose), token);
        log.info("DEV EMAIL to={} purpose={} token={}", email, purpose, token);
    }

    public Optional<String> latest(String email, TokenPurpose purpose) {
        return Optional.ofNullable(mailbox.get(key(email, purpose)));
    }

    private String key(String email, TokenPurpose purpose) {
        return email.toLowerCase(Locale.ROOT) + ":" + purpose;
    }
}
