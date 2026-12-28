package com.tokenhub.redis;

import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import java.util.function.Supplier;

/** Redis 在这个项目里只用来加速和保护，不放钱。所以它挂了，网关不能跟着挂：记一行日志，用默认值继续。 */
@Slf4j
@Component
public class RedisGuard {

    public <T> T call(String what, T fallback, Supplier<T> action) {
        try {
            return action.get();
        } catch (DataAccessException e) {                      // 连不上、超时，都是它的子类
            log.warn("redis unavailable for {}, carrying on without it: {}", what, e.getMessage());
            return fallback;
        }
    }
}
