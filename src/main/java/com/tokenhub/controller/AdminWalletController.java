package com.tokenhub.controller;

import com.tokenhub.dto.GrantRequest;
import com.tokenhub.dto.GrantResponse;
import com.tokenhub.dto.GrantResult;
import com.tokenhub.dto.LedgerEntryResponse;
import com.tokenhub.dto.LedgerPage;
import com.tokenhub.dto.WalletResponse;
import com.tokenhub.entity.LedgerEntry;
import com.tokenhub.service.WalletService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.List;

@RestController
@RequestMapping("/api/admin/wallets")
@RequiredArgsConstructor
public class AdminWalletController {

    private static final int MAX_PAGE_SIZE = 100;

    private final WalletService walletService;

    @PostMapping("/{userId}/grants")      // 给某个成员加额度               // 接口 3.4
    public ResponseEntity<GrantResponse> grant(@PathVariable Long userId, @Valid @RequestBody GrantRequest req) {
        GrantResult result = walletService.grant(userId, new BigDecimal(req.amount()), req.idempotencyKey(), req.note());
        return ResponseEntity.status(HttpStatus.CREATED).body(GrantResponse.from(result));
    }

    @GetMapping("/{userId}")     // 查某人额度                          // 接口 3.5
    public WalletResponse get(@PathVariable Long userId) {
        return WalletResponse.from(walletService.get(userId));
    }

    @GetMapping("/{userId}/ledger")     //点击某个成员的流水按钮                   // 接口 3.6
    public LedgerPage ledger(@PathVariable Long userId,
                             @RequestParam(required = false) Long cursor,
                             @RequestParam(defaultValue = "50") int size) {
        int limit = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
        List<LedgerEntry> entries = walletService.ledger(userId, cursor, limit);
        List<LedgerEntryResponse> items = entries.stream().map(LedgerEntryResponse::from).toList();
        Long nextCursor = entries.size() == limit ? entries.getLast().getId() : null;
        return new LedgerPage(items, nextCursor);
    }
}