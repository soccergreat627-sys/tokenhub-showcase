package com.tokenhub.dto;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;

public record GrantResponse(Long ledgerId, Long userId, String entryType,
                            String amount, String balanceAfter, OffsetDateTime createdAt) {

    public static GrantResponse from(GrantResult r) {
        return new GrantResponse(r.ledgerId(), r.userId(), "GRANT",
                r.amount().toPlainString(), r.balanceAfter().toPlainString(),
                r.createdAt().atOffset(ZoneOffset.UTC));
    }
}
