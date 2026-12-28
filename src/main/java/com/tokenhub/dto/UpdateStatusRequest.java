package com.tokenhub.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

public record UpdateStatusRequest(
        @NotBlank @Pattern(regexp = "ACTIVE|DISABLED", message = "must be ACTIVE or DISABLED")
        String status
) {
}
