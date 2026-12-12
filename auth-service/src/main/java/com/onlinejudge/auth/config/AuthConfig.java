package com.onlinejudge.auth.config;

import com.onlinejudge.common.client.InternalSecretRequestInterceptor;
import com.onlinejudge.common.exception.ServiceUnavailableException;
import com.onlinejudge.common.exception.UnauthorizedException;
import com.onlinejudge.common.web.InternalProperties;
import feign.codec.ErrorDecoder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class AuthConfig {

    @Bean
    public InternalSecretRequestInterceptor internalSecretRequestInterceptor(InternalProperties properties) {
        return new InternalSecretRequestInterceptor(properties.secret());
    }

    @Bean
    public ErrorDecoder authErrorDecoder() {
        return (methodKey, response) -> {
            if (response.status() == 401 || response.status() == 403) {
                return new UnauthorizedException("invalid credentials");
            }
            return new ServiceUnavailableException("user-service unavailable");
        };
    }
}
