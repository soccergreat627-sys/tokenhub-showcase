package com.tokenhub.service;


import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import com.tokenhub.common.BizException;
import com.tokenhub.entity.ApiKey;
import com.tokenhub.mapper.ApiKeyMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;


@Service
@RequiredArgsConstructor
public class ApiKeyService {

    private static final String PREFIX = "sk-th-";
    private static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final int RANDOM_LENGTH = 32;
    static final int MAX_ACTIVE_KEYS = 20;

    /** Result of creating a key: the entity plus the plaintext, which exists only in this object. */
    public record CreatedKey(ApiKey entity, @com.fasterxml.jackson.annotation.JsonIgnore String plaintext) {
        @Override public String toString() { return "CreatedKey[id=" + entity.getId() + "]"; }
    }

    private final ApiKeyMapper apiKeyMapper;
    private final JdbcTemplate db;
    private final ApiKeyAuthService auth;
    private final SecureRandom random = new SecureRandom();

    static String sha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    static String hint(String plaintext) {
        return plaintext.substring(0, 10) + "..." + plaintext.substring(plaintext.length() - 4);
    }

    private String randomString(int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        }
        return sb.toString();
    }

    @Transactional
    public CreatedKey create(Long userId, String name) {
        return create(userId, name, null, false);
    }

    @Transactional
    public CreatedKey create(Long userId, String name, OffsetDateTime expiresAt, boolean requireIdempotency) {
        // 自助创建和管理员签发都先锁住同一成员，防止并发请求一起通过数量检查。
        var rows = db.query("select status,role,now(3) from users where id=? for update", (rs, i) -> {
            if (!"MEMBER".equals(rs.getString("role"))) {
                throw BizException.forbidden("MEMBER_REQUIRED", "只有成员账号可以持有 API Key");
            }
            if (!"ACTIVE".equals(rs.getString(1))) {
                throw BizException.conflict("ACCOUNT_DISABLED", "停用的账号不能发放密钥");
            }
            return rs.getObject(3, LocalDateTime.class);
        }, userId);
        if (rows.isEmpty()) throw BizException.notFound("USER_NOT_FOUND", "user " + userId + " not found");
        LocalDateTime expiry = null;
        if (expiresAt != null) {
            var instant = expiresAt.toInstant().truncatedTo(ChronoUnit.MILLIS);
            if (!instant.isAfter(rows.getFirst().toInstant(ZoneOffset.UTC)) ||
                    !instant.isBefore(LocalDateTime.of(10000,1,1,0,0).toInstant(ZoneOffset.UTC))) {
                throw BizException.badRequest("INVALID_KEY_EXPIRY", "密钥到期时间应晚于当前时间，且年份不能超过 9999");
            }
            expiry = LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
        }
        int active = db.queryForObject("""
                select count(*) from api_keys where user_id=? and status='ACTIVE'
                and (expires_at is null or expires_at>now(3))
                """, Integer.class, userId);
        if (active >= MAX_ACTIVE_KEYS) {
            throw BizException.conflict("KEY_LIMIT_REACHED", "每位成员最多可持有 " + MAX_ACTIVE_KEYS + " 把有效密钥");
        }
        String plaintext = PREFIX + randomString(RANDOM_LENGTH);

        ApiKey key = new ApiKey();
        key.setUserId(userId);
        key.setName(name);
        key.setKeyHash(sha256(plaintext));
        key.setKeyHint(hint(plaintext));
        key.setStatus("ACTIVE");
        key.setExpiresAt(expiry);
        key.setRequireIdempotency(requireIdempotency);
        apiKeyMapper.insert(key);

        return new CreatedKey(apiKeyMapper.selectById(key.getId()), plaintext);
    }

    @Transactional
    public void revoke(long userId, long keyId) {
        var hashes = db.queryForList("select key_hash from api_keys where user_id=? and id=? for update",
                String.class, userId, keyId);
        if (hashes.isEmpty()) {
            throw BizException.notFound("KEY_NOT_FOUND", "没有这把密钥");
        }
        db.update("update api_keys set status='DISABLED' where user_id=? and id=?", userId, keyId);
        auth.forgetHashes(hashes);
    }

    // Time-dependent reads must not reuse MyBatis' transaction-local cached rows after JDBC updates.
    private static final String KEY_LIST = """
            select k.id,k.user_id,k.name,k.key_hint,k.created_at,k.last_used_at,k.require_idempotency,k.expires_at,
                case when k.status='ACTIVE' and k.expires_at<=now(3) then 'EXPIRED' else k.status end as status
            from api_keys k join users u on u.id=k.user_id where k.user_id=?
            """;
    private static final BeanPropertyRowMapper<ApiKey> KEY_ROW = BeanPropertyRowMapper.newInstance(ApiKey.class);

    public List<ApiKey> listByUser(Long userId) {
        return db.query(KEY_LIST+" order by k.id", KEY_ROW, userId);
    }

    public List<ApiKey> activeForUser(long userId) {
        return db.query(KEY_LIST+"""
                and u.status='ACTIVE' and binary u.role='MEMBER' and k.status='ACTIVE'
                and (k.expires_at is null or k.expires_at>now(3)) order by k.id
                """, KEY_ROW, userId);
    }

    /** A numeric selector is only meaningful within an authenticated account. */
    public long forPlayground(long userId, String selected) {
        if (selected != null && !selected.matches("[1-9][0-9]{0,18}")) {
            throw BizException.badRequest("INVALID_CALL_KEY", "请选择一把有效的调用密钥");
        }
        var ids = db.queryForList("""
                select k.id from api_keys k join users u on u.id=k.user_id
                where k.user_id=? and u.status='ACTIVE' and binary u.role='MEMBER' and k.status='ACTIVE'
                and (k.expires_at is null or k.expires_at>now(3))
                and (? is null or k.id=cast(? as unsigned)) order by k.id limit 1
                """, Long.class, userId, selected, selected);
        if (!ids.isEmpty()) return ids.getFirst();
        throw BizException.forbidden("NO_CALL_KEY","请在 API Key 管理中创建或选择一把有效密钥");
    }

    /** Internal lookup only. Authorization also requires an active user, active key and expiry check. */
    public ApiKey findByPlaintext(String plaintext) {
        return apiKeyMapper.selectOne(new LambdaQueryWrapper<ApiKey>()
                .eq(ApiKey::getKeyHash, sha256(plaintext)));
    }


}
