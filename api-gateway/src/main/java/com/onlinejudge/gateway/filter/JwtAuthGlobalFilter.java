package com.onlinejudge.gateway.filter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.common.exception.UnauthorizedException;
import com.onlinejudge.common.security.AuthContext;
import com.onlinejudge.common.security.JwtService;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

@Component
public class JwtAuthGlobalFilter implements GlobalFilter, Ordered {

    public static final String USER_ID_ATTR = "gateway.userId";

    private final JwtService jwtService;
    private final ObjectMapper mapper;

    public JwtAuthGlobalFilter(JwtService jwtService, ObjectMapper mapper) {
        this.jwtService = jwtService;
        this.mapper = mapper;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        // strip client-supplied identity headers on EVERY route before anything else:
        // downstream services trust these unconditionally (gateway-network model)
        ServerWebExchange stripped = exchange.mutate()
                .request(exchange.getRequest().mutate()
                        .headers(headers -> {
                            headers.remove("X-User-Id");
                            headers.remove("X-User-Role");
                        })
                        .build())
                .build();

        Route route = stripped.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        String authMode = route == null ? "public" : String.valueOf(route.getMetadata().getOrDefault("auth", "public"));

        String authorization = stripped.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (authorization != null && authorization.startsWith("Bearer ")) {
            AuthContext context;
            try {
                context = jwtService.parse(authorization.substring(7));
            } catch (UnauthorizedException e) {
                return unauthorized(stripped, e.getMessage());
            }
            ServerWebExchange authenticated = stripped.mutate()
                    .request(stripped.getRequest().mutate()
                            .header("X-User-Id", context.userId().toString())
                            .header("X-User-Role", context.role().name())
                            .build())
                    .build();
            authenticated.getAttributes().put(USER_ID_ATTR, context.userId().toString());
            return chain.filter(authenticated);
        }
        if ("required".equals(authMode)) {
            return unauthorized(stripped, "authentication required");
        }
        return chain.filter(stripped);
    }

    private Mono<Void> unauthorized(ServerWebExchange exchange, String message) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.UNAUTHORIZED);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        ApiResponse<Void> body = ApiResponse.fail("UNAUTHORIZED", message);
        // MDC is empty on Netty event loops — set the trace id explicitly
        body.setTraceId(exchange.getAttribute(TraceGlobalFilter.TRACE_ATTR));
        try {
            DataBuffer buffer = response.bufferFactory().wrap(mapper.writeValueAsBytes(body));
            return response.writeWith(Mono.just(buffer));
        } catch (Exception e) {
            return Mono.error(e);
        }
    }

    @Override
    public int getOrder() {
        return -100;
    }
}
