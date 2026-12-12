package com.onlinejudge.user.api;

import java.util.Map;

import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.common.exception.NotFoundException;
import com.onlinejudge.user.domain.TokenPurpose;
import com.onlinejudge.user.service.DevMailbox;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/dev")
@Profile("dev")
public class DevTokenController {

    private final DevMailbox mailbox;

    public DevTokenController(DevMailbox mailbox) {
        this.mailbox = mailbox;
    }

    @GetMapping("/tokens")
    public ApiResponse<Map<String, String>> latestToken(@RequestParam String email, @RequestParam TokenPurpose purpose) {
        String token = mailbox.latest(email, purpose)
                .orElseThrow(() -> new NotFoundException("no token for this email/purpose"));
        return ApiResponse.ok(Map.of("token", token));
    }
}
