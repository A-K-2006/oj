package com.onlinejudge.common.client;

import feign.RequestInterceptor;
import feign.RequestTemplate;

public class InternalSecretRequestInterceptor implements RequestInterceptor {

    private final String secret;

    public InternalSecretRequestInterceptor(String secret) {
        this.secret = secret;
    }

    @Override
    public void apply(RequestTemplate template) {
        template.header("X-Internal-Secret", secret);
    }
}
