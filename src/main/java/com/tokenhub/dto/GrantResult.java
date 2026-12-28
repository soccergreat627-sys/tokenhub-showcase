package com.tokenhub.dto;

import java.math.BigDecimal;
import java.time.LocalDateTime;

public record GrantResult(Long ledgerId, Long userId, BigDecimal amount,
                          BigDecimal balanceAfter, LocalDateTime createdAt) {
}
