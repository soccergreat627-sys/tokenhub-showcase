package com.tokenhub.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record GrantRequest(
        @NotBlank @Pattern(regexp = "^\\d{1,12}(\\.\\d{1,12})?$",
                message = "decimal with at most 12 integer and 12 fraction digits")
        String amount,
        @NotBlank @Size(max = 64, message = "at most 64 characters")
        String idempotencyKey,
        @Size(max = 200, message = "at most 200 characters")
        String note
) {
}
