package com.tokenhub.controller;

import com.tokenhub.dto.ApiKeyCreatedResponse;
import com.tokenhub.dto.ApiKeyResponse;
import com.tokenhub.dto.CreateKeyRequest;
import com.tokenhub.service.ApiKeyService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/admin/users/{userId}/keys")
@RequiredArgsConstructor
public class AdminKeyController {

    private final ApiKeyService apiKeyService;

    @PostMapping    // 接口 3.1：发 key，明文只在这个响应里出现一次
    public ResponseEntity<ApiKeyCreatedResponse> create(@PathVariable Long userId, @Valid @RequestBody CreateKeyRequest req) {
        ApiKeyService.CreatedKey created = apiKeyService.create(userId, req.name(), req.expiresAt(),
                Boolean.TRUE.equals(req.requireIdempotency()));
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiKeyCreatedResponse.from(created));
    }

    @GetMapping     // 接口 3.2：列表，只有前缀和状态
    public List<ApiKeyResponse> list(@PathVariable Long userId) {
        return apiKeyService.listByUser(userId).stream().map(ApiKeyResponse::from).toList();
    }
}
