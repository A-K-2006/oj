package com.onlinejudge.user.api;

import java.util.List;
import java.util.UUID;

import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.common.client.AuthenticatedUser;
import com.onlinejudge.common.client.CredentialsRequest;
import com.onlinejudge.common.exception.BadRequestException;
import com.onlinejudge.user.repo.UserRepository;
import com.onlinejudge.user.service.UserService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/users")
public class InternalUserController {

    private final UserService userService;
    private final UserRepository users;

    public InternalUserController(UserService userService, UserRepository users) {
        this.userService = userService;
        this.users = users;
    }

    @PostMapping("/authenticate")
    public ApiResponse<AuthenticatedUser> authenticate(@RequestBody CredentialsRequest request) {
        return ApiResponse.ok(userService.authenticate(request.email(), request.password()));
    }

    @GetMapping
    public ApiResponse<List<UserLookup>> lookup(@RequestParam("ids") List<UUID> ids) {
        if (ids.isEmpty() || ids.size() > 200) {
            throw new BadRequestException("ids must contain 1..200 entries");
        }
        return ApiResponse.ok(users.findByIdIn(ids).stream()
                .map(u -> new UserLookup(u.getId(), u.getUsername()))
                .toList());
    }

    public record UserLookup(UUID id, String username) {
    }
}
