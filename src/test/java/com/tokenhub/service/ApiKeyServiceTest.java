package com.tokenhub.service;

import com.tokenhub.entity.ApiKey;
import com.tokenhub.entity.User;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Transactional
class ApiKeyServiceTest {

    @Autowired UserService userService;
    @Autowired ApiKeyService apiKeyService;
    @Autowired org.springframework.jdbc.core.JdbcTemplate db;
    @Autowired ApiKeyAuthService auth;

    @Test
    void offsetIsNormalizedAndExpiryAppliesAcrossConsoleAndSdk() {
        var member = userService.create("expiry_" + System.nanoTime(), null);
        var future = java.time.OffsetDateTime.parse("2099-07-01T10:00:00.123456+08:00");
        var issued = apiKeyService.create(member.getId(), "batch", future, true);
        var row = apiKeyService.listByUser(member.getId()).getFirst();
        assertThat(row.getExpiresAt()).isEqualTo(java.time.LocalDateTime.parse("2099-07-01T02:00:00.123"));
        assertThat(row.getRequireIdempotency()).isTrue();
        assertThat(row.getKeyHash()).isNull();
        assertThat(apiKeyService.activeForUser(member.getId()).getFirst().getKeyHash()).isNull();
        assertThat(apiKeyService.forPlayground(member.getId(), row.getId().toString())).isEqualTo(row.getId());
        assertThat(auth.authenticate(issued.plaintext())).isNotNull();
        db.update("update api_keys set expires_at=now(3) where id=?", row.getId());
        assertThat(apiKeyService.listByUser(member.getId()).getFirst().getStatus()).isEqualTo("EXPIRED");
        assertThat(apiKeyService.activeForUser(member.getId())).isEmpty();
        assertThat(auth.authenticate(issued.plaintext())).isNull();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> apiKeyService.forPlayground(member.getId(), null))
                .isInstanceOf(com.tokenhub.common.BizException.class);
        db.update("update api_keys set status='DISABLED' where id=?", row.getId());
        assertThat(apiKeyService.listByUser(member.getId()).getFirst().getStatus()).isEqualTo("DISABLED");
    }

    @Test
    void plaintextAndDigestStayOutOfDiagnosticRepresentations() {
        var user = userService.create("redacted_" + System.nanoTime(), null);
        var issued = apiKeyService.create(user.getId(), "demo");
        var dto = com.tokenhub.dto.ApiKeyCreatedResponse.from(issued);
        var text = issued.toString() + issued.entity() + dto;
        assertThat(text).doesNotContain(issued.plaintext(), issued.entity().getKeyHash());
        assertThat(dto.key()).isEqualTo(issued.plaintext());
        var login = new com.tokenhub.controller.SessionController.Login("u", "secret-password");
        var session = new ConsoleSessions.Session("secret-token", "MEMBER", "u");
        assertThat(login.toString() + session).doesNotContain("secret-password", "secret-token");
    }

    @Test
    void sha256IsDeterministicAnd64Hex() {
        assertThat(ApiKeyService.sha256("hello")).isEqualTo(ApiKeyService.sha256("hello"));
        assertThat(ApiKeyService.sha256("hello")).hasSize(64).matches("[0-9a-f]+");
        assertThat(ApiKeyService.sha256("hello")).isNotEqualTo(ApiKeyService.sha256("hellp"));   // avalanche
    }

    @Test
    void createdKeyHasExpectedShapeAndOnlyTheHashIsStored() {
        User user = userService.create("ivy_" + System.nanoTime(), null);

        ApiKeyService.CreatedKey created = apiKeyService.create(user.getId(), "laptop");

        String plaintext = created.plaintext();
        assertThat(plaintext).startsWith("sk-th-").hasSize(6 + 32);
        ApiKey stored = created.entity();
        assertThat(stored.getKeyHash()).isEqualTo(ApiKeyService.sha256(plaintext));   // hash, not plaintext
        assertThat(stored.getKeyHash()).isNotEqualTo(plaintext);
        assertThat(stored.getKeyHint()).startsWith("sk-th-").contains("...").endsWith(plaintext.substring(plaintext.length() - 4));
        assertThat(stored.getStatus()).isEqualTo("ACTIVE");
        assertThat(stored.getCreatedAt()).isNotNull();
    }

    @Test
    void findByPlaintextRoundTripsAndUnknownKeyIsNull() {
        User user = userService.create("jon_" + System.nanoTime(), null);
        ApiKeyService.CreatedKey created = apiKeyService.create(user.getId(), "agent");

        ApiKey found = apiKeyService.findByPlaintext(created.plaintext());
        assertThat(found).isNotNull();
        assertThat(found.getId()).isEqualTo(created.entity().getId());

        assertThat(apiKeyService.findByPlaintext("sk-th-definitely-not-a-key")).isNull();
    }
}
