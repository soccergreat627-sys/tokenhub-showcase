package com.tokenhub.dto;

import com.tokenhub.service.ApiKeyService;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/** Returned once, right after creation: the only place the plaintext ever appears. */
public record ApiKeyCreatedResponse(Long id, String name, String key, String keyHint, String status,
                                    OffsetDateTime createdAt, OffsetDateTime expiresAt, boolean requireIdempotency) {

    @Override
    public String toString() {
        return "ApiKeyCreatedResponse[id=" + id + ", keyHint=" + keyHint + "]";
    }

    public static ApiKeyCreatedResponse from(ApiKeyService.CreatedKey created) {
        var k = created.entity();
        return new ApiKeyCreatedResponse(k.getId(), k.getName(), created.plaintext(), k.getKeyHint(),
                k.getStatus(), k.getCreatedAt().atOffset(ZoneOffset.UTC),
                k.getExpiresAt() == null ? null : k.getExpiresAt().atOffset(ZoneOffset.UTC),
                Boolean.TRUE.equals(k.getRequireIdempotency()));
    }
}
