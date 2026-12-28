package com.tokenhub.dto;

import com.tokenhub.entity.User;
import com.tokenhub.entity.Wallet;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;

public record UserResponse(Long id, String username, String role, String status,
                           String balance, String reserved, String available, OffsetDateTime createdAt) {

    public static UserResponse from (User user, Wallet wallet){
        return new UserResponse(
                user.getId(), user.getUsername(), user.getRole(), user.getStatus(),
                wallet.getBalance().toPlainString(),
                wallet.getReserved().toPlainString(),
                wallet.getBalance().subtract(wallet.getReserved()).toPlainString(),
                user.getCreatedAt().atOffset(ZoneOffset.UTC));

    }




}
