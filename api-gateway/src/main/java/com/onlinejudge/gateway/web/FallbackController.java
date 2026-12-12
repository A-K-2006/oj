package com.onlinejudge.gateway.web;

import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.gateway.filter.TraceGlobalFilter;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

@RestController
public class FallbackController {

    @RequestMapping("/fallback")
    public Mono<ResponseEntity<ApiResponse<Void>>> fallback(ServerWebExchange exchange) {
        ApiResponse<Void> body = ApiResponse.fail("SERVICE_UNAVAILABLE", "dependency unavailable");
        body.setTraceId(exchange.getAttribute(TraceGlobalFilter.TRACE_ATTR));
        return Mono.just(ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(body));
    }
}
