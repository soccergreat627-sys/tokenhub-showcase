package com.tokenhub.controller;

import com.tokenhub.service.ConsoleSessions;
import com.tokenhub.common.RateLimitedException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import com.tokenhub.redis.RateLimiter;
import org.springframework.web.bind.annotation.*;


@RestController
@RequiredArgsConstructor
public class SessionController {
    private final ConsoleSessions sessions;
    private final RateLimiter limiter;
    private final com.tokenhub.mapper.UserMapper users;
    private final com.tokenhub.config.DemoMode mode;

    public record Profile(String username,String role,boolean localSimulation) {}

    @GetMapping("/api/session")
    public Profile current() {
        var me=com.tokenhub.common.AuthContext.current();
        return new Profile(users.selectById(me.userId()).getUsername(),me.role(),mode.localOnly());
    }

    @DeleteMapping("/api/session")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    public void logout(@RequestHeader("Authorization") String authorization) {
        sessions.logout(authorization.substring("Bearer ".length()).trim());
    }
    public record Login(@NotBlank @Size(max=64) String username,@NotNull @Size(max=120) String password) {
        @Override public String toString() { return "Login[redacted]"; }
    }
    public record Password(@NotBlank @Size(min=12,max=120) String password) {
        @Override public String toString() { return "Password[redacted]"; }
    }

    public record LoginResult(String token,String role,String username,boolean localSimulation) {
        @Override public String toString() { return "LoginResult[role=" + role + "]"; }
    }

    @PostMapping("/api/session")
    public LoginResult login(@RequestBody @Valid Login body, HttpServletRequest http) {
        var decision = limiter.login(http.getRemoteAddr());
        if (!decision.allowed()) throw RateLimitedException.login(decision.waitMillis());
        var session = sessions.login(body.username(),body.password());
        return new LoginResult(session.token(), session.role(), session.username(), mode.localOnly());
    }

    @PutMapping("/api/admin/users/{id}/password")
    public void password(@PathVariable long id,@RequestBody @Valid Password body) {
        sessions.setPassword(id,body.password());
    }
}
