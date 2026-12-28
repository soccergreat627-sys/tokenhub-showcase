package com.tokenhub.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record CreateKeyRequest(
        @NotBlank @Size(max = 64)
        String name,
        java.time.OffsetDateTime expiresAt,
        Boolean requireIdempotency) {

}
