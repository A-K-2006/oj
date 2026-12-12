package com.onlinejudge.gateway.ratelimit;

import java.net.InetSocketAddress;

import com.onlinejudge.gateway.filter.JwtAuthGlobalFilter;
import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import static org.assertj.core.api.Assertions.assertThat;

class UserOrIpKeyResolverTest {

    private final UserOrIpKeyResolver resolver = new UserOrIpKeyResolver();

    @Test
    void authenticatedRequestKeyedByUserId() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/contests").remoteAddress(new InetSocketAddress("203.0.113.7", 1234)));
        exchange.getAttributes().put(JwtAuthGlobalFilter.USER_ID_ATTR, "user-42");
        assertThat(resolver.resolve(exchange).block()).isEqualTo("user:user-42");
    }

    @Test
    void anonymousRequestKeyedByRemoteAddress() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/contests").remoteAddress(new InetSocketAddress("203.0.113.7", 1234)));
        assertThat(resolver.resolve(exchange).block()).isEqualTo("ip:203.0.113.7");
    }

    @Test
    void clientControlledForwardedForIgnored() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/contests")
                        .remoteAddress(new InetSocketAddress("203.0.113.7", 1234))
                        .header("X-Forwarded-For", "1.2.3.4"));
        assertThat(resolver.resolve(exchange).block()).isEqualTo("ip:203.0.113.7");
    }
}
