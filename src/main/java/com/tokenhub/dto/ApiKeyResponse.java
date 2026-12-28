package com.tokenhub.dto;

import com.tokenhub.entity.ApiKey;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/** A key as shown in lists: never the hash, never the plaintext. */
public record ApiKeyResponse(Long id, String name, String keyHint, String status,
                             OffsetDateTime createdAt, OffsetDateTime lastUsedAt, boolean requireIdempotency,
                             OffsetDateTime expiresAt) {

    public static ApiKeyResponse from(ApiKey k) {
        return new ApiKeyResponse(k.getId(), k.getName(), k.getKeyHint(), k.getStatus(),
                k.getCreatedAt().atOffset(ZoneOffset.UTC),
                k.getLastUsedAt() == null ? null : k.getLastUsedAt().atOffset(ZoneOffset.UTC),
                Boolean.TRUE.equals(k.getRequireIdempotency()),
                k.getExpiresAt() == null ? null : k.getExpiresAt().atOffset(ZoneOffset.UTC));
    }
}
