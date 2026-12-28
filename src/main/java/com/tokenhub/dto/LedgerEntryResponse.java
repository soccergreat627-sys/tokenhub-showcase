package com.tokenhub.dto;

import com.tokenhub.entity.LedgerEntry;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;

public record LedgerEntryResponse(Long id, String entryType, String amount, String idemKey,
                                  String note, Long createdBy, OffsetDateTime createdAt) {

    public static LedgerEntryResponse from(LedgerEntry e) {
        return new LedgerEntryResponse(e.getId(), e.getEntryType(), e.getAmount().toPlainString(),
                e.getIdemKey(), e.getNote(), e.getCreatedBy(),
                e.getCreatedAt().atOffset(ZoneOffset.UTC));
    }
}
