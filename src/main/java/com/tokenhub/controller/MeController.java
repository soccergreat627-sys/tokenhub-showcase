package com.tokenhub.controller;

import com.tokenhub.common.AuthContext;
import com.tokenhub.dto.LedgerEntryResponse;
import com.tokenhub.dto.LedgerPage;
import com.tokenhub.dto.WalletResponse;
import com.tokenhub.entity.LedgerEntry;
import com.tokenhub.service.WalletService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Endpoints for the calling member: "who am I" comes from the account session, never from the URL. */
@RestController
@RequestMapping("/api/me")
@RequiredArgsConstructor
public class MeController {

    private static final int MAX_PAGE_SIZE = 100;

    private final WalletService walletService;
    private final com.tokenhub.service.ApiKeyService keys;

    @GetMapping("/keys")
    public List<com.tokenhub.dto.ApiKeyResponse> keys() {
        return keys.activeForUser(AuthContext.currentUserId()).stream()
                .map(com.tokenhub.dto.ApiKeyResponse::from).toList();
    }

    @GetMapping("/wallet")       // 接口 3.3
    public WalletResponse wallet() {
        return WalletResponse.from(walletService.get(AuthContext.currentUserId()));
    }

    @GetMapping("/ledger")       // 接口 3.4
    public LedgerPage ledger(@RequestParam(required = false) Long cursor,
                             @RequestParam(defaultValue = "50") int size) {
        int limit = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
        List<LedgerEntry> entries = walletService.ledger(AuthContext.currentUserId(), cursor, limit);
        List<LedgerEntryResponse> items = entries.stream().map(LedgerEntryResponse::from).toList();
        Long nextCursor = entries.size() == limit ? entries.getLast().getId() : null;
        return new LedgerPage(items, nextCursor);
    }
}