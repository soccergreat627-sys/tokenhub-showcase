package com.tokenhub.service;


import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.tokenhub.common.AuthContext;
import com.tokenhub.common.BizException;
import com.tokenhub.common.Principal;
import com.tokenhub.dto.GrantResult;
import com.tokenhub.entity.LedgerEntry;
import com.tokenhub.entity.Wallet;
import com.tokenhub.mapper.LedgerMapper;
import com.tokenhub.mapper.WalletMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class WalletService {

    private final WalletMapper walletMapper;
    private final LedgerMapper ledgerMapper;

    // 加额度
    @org.springframework.resilience.annotation.Retryable(includes=org.springframework.dao.PessimisticLockingFailureException.class,
            maxRetries=3,delay=20,jitter=20)
    @Transactional
    public GrantResult grant(Long userId, BigDecimal amount, String idempotencyKey, String note){
        if(amount == null || amount.signum() <= 0 || amount.stripTrailingZeros().scale() > 12
                || amount.compareTo(BigDecimal.TEN.pow(12)) >= 0){
            throw BizException.badRequest("INVALID_AMOUNT", "额度必须为正，整数和小数各最多 12 位");
        }
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 64) {
            throw BizException.badRequest("INVALID_IDEMPOTENCY_KEY", "需提供不超过 64 个字符的幂等键");
        }

        LedgerEntry ledgerEntry = new LedgerEntry();
        ledgerEntry.setUserId(userId);
        ledgerEntry.setEntryType("GRANT");
        ledgerEntry.setIdemKey("grant:" + idempotencyKey);
        ledgerEntry.setNote(note);
        ledgerEntry.setAmount(amount);

        Principal operator = AuthContext.current();
        ledgerEntry.setCreatedBy(operator == null ? null : operator.userId());

        try {
            ledgerMapper.insert(ledgerEntry);
        } catch (DuplicateKeyException e) {
            LedgerEntry prior = ledgerMapper.existingGrant(ledgerEntry.getIdemKey());
            if (prior == null || !"GRANT".equals(prior.getEntryType())
                    || !ledgerEntry.getIdemKey().equals(prior.getIdemKey())
                    || !Objects.equals(userId,prior.getUserId()) || amount.compareTo(prior.getAmount()) != 0
                    || !Objects.equals(note,prior.getNote())) {
                throw BizException.conflict("GRANT_CONFLICT", "该幂等键与已有充值不符，本次未入账，请核对原流水");
            }
            throw BizException.conflict("DUPLICATE_IDEMPOTENCY_KEY", "相同充值已成功，请勿重复入账");
        }

        int rows = walletMapper.addBalance(userId, amount);
        if (rows != 1 ){
            if(walletMapper.selectById(userId)!=null) throw BizException.conflict("WALLET_LIMIT","超过钱包余额上限");
            throw BizException.notFound("USER_NOT_FOUND", "no user id");
        }

        LedgerEntry saved = ledgerMapper.selectById(ledgerEntry.getId());
        Wallet wallet = walletMapper.selectById(userId);

        return new GrantResult(saved.getId(), userId, saved.getAmount(),
                wallet.getBalance(), saved.getCreatedAt());
    }

    public Wallet get(Long userId){
        Wallet wallet = walletMapper.selectById(userId);
        if (wallet == null){
            throw BizException.notFound("USER_NOT_FOUND", "cant find this user in wallets");
        }
        return wallet;
    }

    public Map<Long, Wallet> getByUserIds(List<Long> userIds) {
        if (userIds.isEmpty()) {
            return Map.of();
        }
        return walletMapper.selectByIds(userIds).stream()
                .collect(Collectors.toMap(Wallet::getUserId, w -> w));
    }

    public List<LedgerEntry> ledger(Long userId, Long cursor, int size){
        get(userId);  // 判断是否不存在用户信息
        if (size < 1 || size > 100) {
            throw BizException.badRequest("INVALID_PAGE_SIZE", "size must be between 1 and 100");
        }
        LambdaQueryWrapper<LedgerEntry> query = new LambdaQueryWrapper<LedgerEntry>().eq(LedgerEntry::getUserId, userId)  // WHERE user_id = ?
                .lt(cursor != null, LedgerEntry::getId, cursor) //   AND id < ?   只在传了 cursor 时加
                .orderByDesc(LedgerEntry::getId)                // ORDER BY id DESC
                .last("LIMIT " + size);// LIMIT ?
        return ledgerMapper.selectList(query);
    }




}
