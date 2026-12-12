package com.onlinejudge.gateway.filter;

import java.util.UUID;

import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

@Component
public class TraceGlobalFilter implements GlobalFilter, Ordered {

    public static final String TRACE_ATTR = "gateway.traceId";

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String traceId = exchange.getRequest().getHeaders().getFirst("X-Trace-Id");
        if (traceId == null || traceId.isBlank()) {
            traceId = UUID.randomUUID().toString();
        }
        exchange.getAttributes().put(TRACE_ATTR, traceId);
        exchange.getResponse().getHeaders().set("X-Trace-Id", traceId);
        // downstream services echo X-Trace-Id too; NettyWriteResponseFilter merges those
        // headers in, so collapse to one value just before the response commits
        String finalTraceId = traceId;
        exchange.getResponse().beforeCommit(() -> {
            exchange.getResponse().getHeaders().set("X-Trace-Id", finalTraceId);
            return Mono.empty();
        });
        ServerWebExchange mutated = exchange.mutate()
                .request(exchange.getRequest().mutate().header("X-Trace-Id", traceId).build())
                .build();
        return chain.filter(mutated);
    }

    @Override
    public int getOrder() {
        return -200;
    }
}
