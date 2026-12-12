package com.onlinejudge.gateway.filter;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

@Component
public class MetricsGlobalFilter implements GlobalFilter, Ordered {

    private final MeterRegistry registry;

    public MetricsGlobalFilter(MeterRegistry registry) {
        this.registry = registry;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        Timer.Sample sample = Timer.start(registry);
        // doFinally also fires when the rate limiter short-circuits with 429, so
        // rejected traffic lands in the same timer as proxied traffic
        return chain.filter(exchange).doFinally(signal -> {
            HttpStatusCode status = exchange.getResponse().getStatusCode();
            sample.stop(Timer.builder("gateway.requests")
                    .tag("status", status == null ? "unknown" : String.valueOf(status.value()))
                    .register(registry));
        });
    }

    @Override
    public int getOrder() {
        return -300;
    }
}
