package com.tokenhub.dto;

import java.util.List;

public record LedgerPage(List<LedgerEntryResponse> items, Long nextCursor) {
}
