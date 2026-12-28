package com.tokenhub.job;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.tokenhub.entity.User;
import com.tokenhub.mapper.UserMapper;
import com.tokenhub.service.UserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
/** Existing passwords are never overwritten during startup. */
@Slf4j
@Component
@RequiredArgsConstructor
public class AdminBootstrap implements ApplicationRunner {

    private final UserMapper userMapper;
    private final UserService userService;
    private final com.tokenhub.service.ConsoleSessions sessions;
    @org.springframework.beans.factory.annotation.Value("${ADMIN_INITIAL_PASSWORD:}")
    private String initialPassword;


    private User firstActiveAdmin() {
        return userMapper.selectOne(new LambdaQueryWrapper<User>()
                .eq(User::getRole, "ADMIN")
                .eq(User::getStatus, "ACTIVE")
                .orderByAsc(User::getId)
                .last("LIMIT 1"));
    }

    @Override
    public void run(ApplicationArguments args) {
        if (sessions.hasConfiguredAdmin()) return;
        if (initialPassword.isBlank()) {
            log.warn("No console password configured. Set ADMIN_INITIAL_PASSWORD for the first administrator.");
            return;
        }
        if (initialPassword.length()<12 || initialPassword.length()>120)
            throw new IllegalStateException("ADMIN_INITIAL_PASSWORD must have 12 to 120 characters");
        User admin = firstActiveAdmin();
        if (admin == null) {
            try {
                admin = userService.create("admin", "ADMIN");
            } catch (com.tokenhub.common.BizException duplicate) {
                if (!"USER_EXISTS".equals(duplicate.getCode())) throw duplicate;
                admin = firstActiveAdmin();
                if (admin == null) throw duplicate;
            }
        }
        sessions.initializeAdminPassword(admin.getId(), initialPassword);
    }
}
