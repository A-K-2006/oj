package com.onlinejudge.gateway.ratelimit;

import java.net.InetSocketAddress;

import com.onlinejudge.gateway.filter.JwtAuthGlobalFilter;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

@Component("userOrIpKeyResolver")
public class UserOrIpKeyResolver implements KeyResolver {

    @Override
    public Mono<String> resolve(ServerWebExchange exchange) {
        String userId = exchange.getAttribute(JwtAuthGlobalFilter.USER_ID_ATTR);
        if (userId != null) {
            return Mono.just("user:" + userId);
        }
        // remote address only — X-Forwarded-For is client-controlled and would bypass the limit
        InetSocketAddress remote = exchange.getRequest().getRemoteAddress();
        String ip = remote != null && remote.getAddress() != null ? remote.getAddress().getHostAddress() : "unknown";
        return Mono.just("ip:" + ip);
    }
}
