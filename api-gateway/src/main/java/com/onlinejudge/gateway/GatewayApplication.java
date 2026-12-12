package com.onlinejudge.gateway;

import com.onlinejudge.common.security.JwtProperties;
import com.onlinejudge.common.security.JwtService;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Import;

// scan only the gateway package: common's servlet filters must not instantiate here;
// JwtService is a plain POJO and safe to import into the reactive context
@SpringBootApplication(scanBasePackages = "com.onlinejudge.gateway")
@Import(JwtService.class)
@EnableConfigurationProperties(JwtProperties.class)
public class GatewayApplication {

    public static void main(String[] args) {
        SpringApplication.run(GatewayApplication.class, args);
    }
}
