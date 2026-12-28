package com.tokenhub.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.tokenhub.common.Principal;
import com.tokenhub.entity.ApiKey;
import com.tokenhub.mapper.ApiKeyMapper;
import com.tokenhub.redis.KeyCache;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.List;

/** SDK 鉴权。仅在紧接着会查价并再次核验身份的端点，才允许复用缓存里的主键。 */
@Service
@RequiredArgsConstructor
public class ApiKeyAuthService {

    private final ApiKeyMapper apiKeyMapper;
    private final JdbcTemplate db;
    private final KeyCache cache;

    /** 不认识、被禁用、过期，都返回 null。 */
    public Principal authenticate(String plaintext) {
        return resolve(plaintext, false);
    }

    public Principal forQuote(String plaintext) {
        return resolve(plaintext, true);
    }

    private Principal resolve(String plaintext, boolean willQuote) {
        if (plaintext == null || plaintext.isBlank()) return null;
        String hash = ApiKeyService.sha256(plaintext);
        Principal who = willQuote ? cache.get(hash) : null;
        if (who == null) {
            who = checkInDatabase(hash);
        }
        if (who != null && cache.firstUseThisMinute(who.keyId())) {
            apiKeyMapper.touchLastUsed(who.keyId(), hash);
        }
        return who;
    }

    private Principal checkInDatabase(String hash) {
        record Checked(Principal who, LocalDateTime expiresAt) {}
        var rows = db.query("""
                select k.id,k.user_id,u.role,k.expires_at from api_keys k join users u on u.id=k.user_id
                where k.key_hash=? and k.status='ACTIVE' and u.status='ACTIVE' and binary u.role='MEMBER'
                  and (k.expires_at is null or k.expires_at>now(3))
                """, (rs, i) -> new Checked(
                        new Principal(rs.getLong("user_id"), rs.getString("role"), rs.getLong("id"), hash),
                        rs.getObject("expires_at", LocalDateTime.class)), hash);
        if (rows.isEmpty()) return null;
        var result = rows.getFirst();
        cache.put(hash, result.who(), result.expiresAt());
        return result.who();
    }

    /** 成员的状态变了，把他所有 key 的缓存删掉。要等数据库提交以后再删，不然别人会把旧数据又放回去。 */
    public void forget(Long userId) {
        List<String> hashes = apiKeyMapper.selectList(new LambdaQueryWrapper<ApiKey>().eq(ApiKey::getUserId, userId))
                .stream().map(ApiKey::getKeyHash).toList();
        forgetHashes(hashes);
    }

    void forgetHashes(List<String> hashes) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    cache.evict(hashes);
                }
            });
        } else {
            cache.evict(hashes);
        }
    }
}
