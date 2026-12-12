package com.onlinejudge.leaderboard.config;

import com.onlinejudge.common.client.InternalSecretRequestInterceptor;
import com.onlinejudge.common.web.InternalProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class LeaderboardConfig {

    @Bean
    public InternalSecretRequestInterceptor internalSecretRequestInterceptor(InternalProperties properties) {
        return new InternalSecretRequestInterceptor(properties.secret());
    }
}
