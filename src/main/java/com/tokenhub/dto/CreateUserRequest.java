package com.tokenhub.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

public record CreateUserRequest (
    @NotBlank@Pattern(regexp = "^[A-Za-z0-9_]{3,64}$", message = "3-64 letters, digits or underscores")
    String username,
    @Pattern(regexp = "MEMBER|ADMIN", message = "must be MEMBER or ADMIN")
    String role){

}



