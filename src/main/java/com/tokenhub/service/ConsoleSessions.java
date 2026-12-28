package com.tokenhub.service;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.tokenhub.common.BizException;
import com.tokenhub.common.Principal;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import org.springframework.stereotype.Service;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.Duration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.dao.DataAccessException;
import java.util.*;

@Service
public class ConsoleSessions {
    private static final Duration LIFETIME = Duration.ofHours(1);
    private final JdbcTemplate db;
    private final StringRedisTemplate redis;
    private final Pbkdf2PasswordEncoder encoder = new Pbkdf2PasswordEncoder("",16,600000,
            Pbkdf2PasswordEncoder.SecretKeyFactoryAlgorithm.PBKDF2WithHmacSHA256);
    private final String dummy=encoder.encode(UUID.randomUUID().toString());
    // Shared key is mandatory across nodes. Single-node development can use an ephemeral key.
    private final byte[] key;

    public ConsoleSessions(JdbcTemplate db, StringRedisTemplate redis,
        @org.springframework.beans.factory.annotation.Value("${TOKENHUB_SESSION_SECRET:}") String signingKey,
        @org.springframework.beans.factory.annotation.Value("${tokenhub.recovery.single-gateway}") boolean single) {
        this.db=db;
        this.redis=redis;
        if(signingKey.isBlank()){
            if(!single) throw new IllegalStateException("Cluster requires TOKENHUB_SESSION_SECRET");
            key=new byte[32];
            new SecureRandom().nextBytes(key);
        } else {
            key=Base64.getDecoder().decode(signingKey);
            if(key.length!=32) throw new IllegalStateException("Expected a 32-byte session key");
        }
    }

    public boolean hasConfiguredAdmin() {
        return Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from users u join console_accounts a on a.user_id=u.id
                where u.role='ADMIN' and u.status='ACTIVE')
                """,Boolean.class));
    }

    private String encodePassword(String password) {
        if (password==null || password.isBlank() || password.length()<12 || password.length()>120)
            throw BizException.badRequest("PASSWORD_LENGTH","密码长度须为 12 到 120 位");
        return encoder.encode(password);
    }

    /** 双节点同时启动也只初始化一次。已经人工设置的密码和会话版本保持原样。 */
    public void initializeAdminPassword(long user, String password) {
        db.update("""
            insert into console_accounts(user_id,password_hash)
            select id,? from users where id=? and role='ADMIN' and status='ACTIVE'
            on duplicate key update revision=revision
            """, encodePassword(password), user);
    }

    public void setPassword(long user, String password) {
        String hash=encodePassword(password);
        int count=db.update("""
            insert into console_accounts(user_id,password_hash)
            select id,? from users where id=?
            on duplicate key update password_hash=?, revision=revision+1
            """,hash,user,hash);
        if (count==0) throw BizException.notFound("USER_NOT_FOUND","用户不存在");
    }

    public record Session(String token,String role,String username) {
        @Override public String toString() { return "Session[role=" + role + "]"; }
    }

    public Session login(String username,String password) {
        var rows=db.queryForList("""
            select u.id,u.username,u.role,c.password_hash,c.revision
            from users u join console_accounts c on u.id=c.user_id
            where u.username=? and u.status='ACTIVE' and binary u.role in ('ADMIN','MEMBER')
            """,username);
        String hash=rows.isEmpty()?dummy:(String)rows.getFirst().get("password_hash");
        if (!encoder.matches(password,hash) || rows.isEmpty())
            throw BizException.unauthorized("LOGIN_FAILED","用户名或密码错误");
        var row=rows.getFirst();
        var claims=new JWTClaimsSet.Builder().subject(row.get("id").toString()).issuer("tokenhub")
            .jwtID(UUID.randomUUID().toString()).claim("rev",row.get("revision"))
            .expirationTime(Date.from(Instant.now().plus(LIFETIME))).build();
        var token=new SignedJWT(new JWSHeader(JWSAlgorithm.HS256),claims);
        try { token.sign(new MACSigner(key)); }
        catch (JOSEException e) { throw new IllegalStateException(e); }
        try {
            redis.opsForValue().set(sessionKey(claims),claims.getSubject(),LIFETIME);
        } catch (DataAccessException unavailable) {
            throw sessionStoreUnavailable();
        }
        return new Session(token.serialize(),(String)row.get("role"),(String)row.get("username"));
    }

    private static String sessionKey(JWTClaimsSet claims) {
        return "tokenhub:session:"+claims.getJWTID();
    }

    private static BizException sessionStoreUnavailable() {
        return BizException.serviceUnavailable("SESSION_STORE_UNAVAILABLE","登录服务暂时不可用，请稍后重试");
    }

    // The interceptor has already verified this exact bearer token.
    public void logout(String text) {
        try {
            redis.delete(sessionKey(SignedJWT.parse(text).getJWTClaimsSet()));
        } catch (java.text.ParseException ex) {
            throw BizException.unauthorized("UNAUTHORIZED","登录信息无效");
        } catch (DataAccessException unavailable) {
            throw sessionStoreUnavailable();
        }
    }

    public Principal verify(String text) {
        try {
            SignedJWT jwt=SignedJWT.parse(text);
            if (!JWSAlgorithm.HS256.equals(jwt.getHeader().getAlgorithm()) || !jwt.verify(new MACVerifier(key))) return null;
            var claims=jwt.getJWTClaimsSet();
            if (claims.getExpirationTime()==null || !"tokenhub".equals(claims.getIssuer()) || !claims.getExpirationTime().after(new Date())) return null;
            if(claims.getJWTID()==null || claims.getSubject()==null || claims.getLongClaim("rev")==null) return null;
            if(!claims.getSubject().equals(redis.opsForValue().get(sessionKey(claims)))) return null;
            var rows=db.query("""
                select u.id,u.role from users u join console_accounts c on u.id=c.user_id
                where u.id=? and c.revision=? and u.status='ACTIVE' and binary u.role in ('ADMIN','MEMBER')
                """,(rs,i)->new Principal(rs.getLong(1),rs.getString(2),null),
                Long.parseLong(claims.getSubject()),claims.getLongClaim("rev"));
            return rows.isEmpty()?null:rows.getFirst();
        } catch (DataAccessException unavailable) {
            throw sessionStoreUnavailable();
        } catch (JOSEException | java.text.ParseException | IllegalArgumentException e) { return null; }
    }
}
