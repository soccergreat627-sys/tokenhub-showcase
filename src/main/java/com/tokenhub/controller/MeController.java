package com.tokenhub.controller;

import com.tokenhub.common.AuthContext;
import com.tokenhub.dto.ApiKeyCreatedResponse;
import com.tokenhub.dto.ApiKeyResponse;
import com.tokenhub.dto.CreateKeyRequest;
import com.tokenhub.dto.LedgerEntryResponse;
import com.tokenhub.dto.LedgerPage;
import com.tokenhub.dto.WalletResponse;
import com.tokenhub.entity.LedgerEntry;
import com.tokenhub.service.ApiKeyService;
import com.tokenhub.service.WalletService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Endpoints for the calling member: "who am I" comes from the account session, never from the URL. */
@RestController
@RequestMapping("/api/me")
@RequiredArgsConstructor
public class MeController {

    private static final int MAX_PAGE_SIZE = 100;

    private final WalletService walletService;
    private final ApiKeyService keys;

    @GetMapping("/keys")
    public List<ApiKeyResponse> keys() {
        return keys.listByUser(AuthContext.currentUserId()).stream().map(ApiKeyResponse::from).toList();
    }

    @PostMapping("/keys")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiKeyCreatedResponse createKey(@Valid @RequestBody CreateKeyRequest req) {
        return ApiKeyCreatedResponse.from(keys.create(AuthContext.currentUserId(), req.name(), req.expiresAt(),
                Boolean.TRUE.equals(req.requireIdempotency())));
    }

    @DeleteMapping("/keys/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revokeKey(@PathVariable long id) {
        keys.revoke(AuthContext.currentUserId(), id);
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
