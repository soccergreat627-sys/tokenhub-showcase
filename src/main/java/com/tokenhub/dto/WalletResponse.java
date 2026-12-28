package com.tokenhub.dto;

import com.tokenhub.entity.Wallet;

public record WalletResponse(Long userId, String balance, String reserved, String available) {
    public static WalletResponse from(Wallet w) {
        return new WalletResponse(w.getUserId(),
                w.getBalance().toPlainString(),
                w.getReserved().toPlainString(),
                w.getBalance().subtract(w.getReserved()).toPlainString());
    }
}
