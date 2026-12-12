package com.onlinejudge.user.service;

import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

import com.onlinejudge.common.client.AuthenticatedUser;
import com.onlinejudge.common.client.RevokeAllRequest;
import com.onlinejudge.common.exception.ConflictException;
import com.onlinejudge.common.exception.NotFoundException;
import com.onlinejudge.common.exception.UnauthorizedException;
import com.onlinejudge.common.security.Role;
import com.onlinejudge.user.api.dto.RegisterRequest;
import com.onlinejudge.user.api.dto.UserResponse;
import com.onlinejudge.user.client.AuthInternalClient;
import com.onlinejudge.user.domain.TokenPurpose;
import com.onlinejudge.user.domain.User;
import com.onlinejudge.user.repo.UserRepository;
import com.onlinejudge.user.repo.UserTokenRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class UserService {

    private static final Logger log = LoggerFactory.getLogger(UserService.class);

    private final UserRepository users;
    private final UserTokenRepository userTokens;
    private final TokenService tokenService;
    private final PasswordEncoder encoder;
    private final ObjectProvider<DevMailbox> devMailbox;
    private final AuthInternalClient authClient;

    public UserService(UserRepository users, UserTokenRepository userTokens, TokenService tokenService,
                       PasswordEncoder encoder, ObjectProvider<DevMailbox> devMailbox, AuthInternalClient authClient) {
        this.users = users;
        this.userTokens = userTokens;
        this.tokenService = tokenService;
        this.encoder = encoder;
        this.devMailbox = devMailbox;
        this.authClient = authClient;
    }

    @Transactional
    public UserResponse register(RegisterRequest request) {
        String email = request.email().toLowerCase(Locale.ROOT);
        if (users.existsByEmail(email)) {
            throw new ConflictException("email already registered");
        }
        if (users.existsByUsername(request.username())) {
            throw new ConflictException("username already taken");
        }
        User user = new User();
        user.setEmail(email);
        user.setUsername(request.username());
        user.setPasswordHash(encoder.encode(request.password()));
        user.setRole(Role.USER);
        user.setEmailVerified(false);
        try {
            users.saveAndFlush(user);
        } catch (DataIntegrityViolationException e) {
            throw new ConflictException("email or username already taken");
        }
        String token = tokenService.createToken(user.getId(), TokenPurpose.EMAIL_VERIFY, Duration.ofHours(24));
        devMailbox.ifAvailable(mailbox -> mailbox.deliver(email, TokenPurpose.EMAIL_VERIFY, token));
        return UserResponse.from(user);
    }

    @Transactional
    public void verifyEmail(String token) {
        UUID userId = tokenService.consume(token, TokenPurpose.EMAIL_VERIFY);
        User user = users.findById(userId).orElseThrow(() -> new NotFoundException("user not found"));
        user.setEmailVerified(true);
    }

    @Transactional
    public void requestPasswordReset(String rawEmail) {
        String email = rawEmail.toLowerCase(Locale.ROOT);
        users.findByEmail(email).ifPresent(user -> {
            userTokens.deleteByUserIdAndPurpose(user.getId(), TokenPurpose.PASSWORD_RESET);
            String token = tokenService.createToken(user.getId(), TokenPurpose.PASSWORD_RESET, Duration.ofHours(1));
            devMailbox.ifAvailable(mailbox -> mailbox.deliver(email, TokenPurpose.PASSWORD_RESET, token));
        });
    }

    @Transactional
    public void confirmPasswordReset(String token, String newPassword) {
        UUID userId = tokenService.consume(token, TokenPurpose.PASSWORD_RESET);
        User user = users.findById(userId).orElseThrow(() -> new NotFoundException("user not found"));
        user.setPasswordHash(encoder.encode(newPassword));
        try {
            authClient.revokeAll(new RevokeAllRequest(userId));
        } catch (Exception e) {
            // Best-effort for now; Phase 3 replaces this with an outbox event so revocation
            // cannot be lost. Access tokens expire in 15 min regardless.
            log.warn("refresh-token revocation after password reset failed for userId={}", userId, e);
        }
    }

    public AuthenticatedUser authenticate(String rawEmail, String password) {
        String email = rawEmail.toLowerCase(Locale.ROOT);
        Optional<User> user = users.findByEmail(email);
        if (user.isEmpty()) {
            encoder.matches(password, dummyHash());
            throw new UnauthorizedException("invalid credentials");
        }
        if (!encoder.matches(password, user.get().getPasswordHash())) {
            throw new UnauthorizedException("invalid credentials");
        }
        User u = user.get();
        return new AuthenticatedUser(u.getId(), u.getUsername(), u.getRole());
    }

    public UserResponse me(UUID userId) {
        return UserResponse.from(users.findById(userId).orElseThrow(() -> new NotFoundException("user not found")));
    }

    @Transactional
    public UserResponse updateUsername(UUID userId, String username) {
        User user = users.findById(userId).orElseThrow(() -> new NotFoundException("user not found"));
        if (users.existsByUsername(username)) {
            throw new ConflictException("username already taken");
        }
        user.setUsername(username);
        return UserResponse.from(user);
    }

    // Burned on unknown-email logins so response timing does not reveal account existence.
    private String dummyHash() {
        return DummyHolder.HASH;
    }

    private static final class DummyHolder {
        static final String HASH = new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder(12)
                .encode("timing-equalization-dummy");
    }
}
