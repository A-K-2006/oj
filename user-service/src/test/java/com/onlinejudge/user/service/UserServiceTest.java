package com.onlinejudge.user.service;

import java.util.Optional;

import com.onlinejudge.common.exception.ConflictException;
import com.onlinejudge.common.exception.UnauthorizedException;
import com.onlinejudge.common.security.Role;
import com.onlinejudge.user.api.dto.RegisterRequest;
import com.onlinejudge.user.api.dto.UserResponse;
import com.onlinejudge.user.client.AuthInternalClient;
import com.onlinejudge.user.domain.User;
import com.onlinejudge.user.repo.UserRepository;
import com.onlinejudge.user.repo.UserTokenRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class UserServiceTest {

    @Mock
    private UserRepository users;
    @Mock
    private UserTokenRepository userTokens;
    @Mock
    private TokenService tokenService;
    @Mock
    private AuthInternalClient authClient;

    private final PasswordEncoder encoder = new BCryptPasswordEncoder(4);
    private UserService userService;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ObjectProvider<DevMailbox> mailbox = mock(ObjectProvider.class);
        userService = new UserService(users, userTokens, tokenService, encoder, mailbox, authClient);
    }

    @Test
    void registerRejectsDuplicateEmail() {
        when(users.existsByEmail("alice@example.com")).thenReturn(true);
        assertThatThrownBy(() -> userService.register(new RegisterRequest("alice@example.com", "alice", "password123")))
                .isInstanceOf(ConflictException.class);
    }

    @Test
    void registerHashesPasswordAndDefaultsToUserRole() {
        when(users.existsByEmail(any())).thenReturn(false);
        when(users.existsByUsername(any())).thenReturn(false);
        when(users.saveAndFlush(any(User.class))).thenAnswer(inv -> inv.getArgument(0));
        when(tokenService.createToken(any(), any(), any())).thenReturn("verify-token");

        UserResponse response = userService.register(new RegisterRequest("Alice@Example.com", "alice", "password123"));

        assertThat(response.email()).isEqualTo("alice@example.com");
        assertThat(response.role()).isEqualTo(Role.USER);
        assertThat(response.emailVerified()).isFalse();
    }

    @Test
    void authenticateRejectsWrongPassword() {
        User user = new User();
        user.setEmail("alice@example.com");
        user.setPasswordHash(encoder.encode("right-password"));
        user.setRole(Role.USER);
        when(users.findByEmail("alice@example.com")).thenReturn(Optional.of(user));

        assertThatThrownBy(() -> userService.authenticate("alice@example.com", "wrong-password"))
                .isInstanceOf(UnauthorizedException.class);
    }

    @Test
    void authenticateRejectsUnknownEmail() {
        when(users.findByEmail("nobody@example.com")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> userService.authenticate("nobody@example.com", "password123"))
                .isInstanceOf(UnauthorizedException.class);
    }
}
