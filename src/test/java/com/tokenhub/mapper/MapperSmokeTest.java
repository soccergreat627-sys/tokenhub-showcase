package com.tokenhub.mapper;


import com.tokenhub.entity.LedgerEntry;
import com.tokenhub.entity.User;
import com.tokenhub.entity.Wallet;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Transactional
public class MapperSmokeTest {
    @Autowired
    private UserMapper userMapper;
    @Autowired
    private WalletMapper walletMapper;
    @Autowired
    private LedgerMapper ledgerMapper;

    @Test
    void insertAndSelectUser() {
        User user = new User();
        user.setUsername("smoke_" + System.nanoTime());
        userMapper.insert(user);

        assertThat(user.getId()).isNotNull();                 // AUTO_INCREMENT id written back into the object

        User found = userMapper.selectById(user.getId());
        assertThat(found.getUsername()).isEqualTo(user.getUsername());
        assertThat(found.getRole()).isEqualTo("MEMBER");      // database default
        assertThat(found.getStatus()).isEqualTo("ACTIVE");    // database default
        assertThat(found.getCreatedAt()).isNotNull();         // database default
    }

    @Test
    void insertAndSelectWallet() {
        Wallet wallet = new Wallet();
        wallet.setUserId(999_999L);                           // INPUT id: we supply it ourselves
        walletMapper.insert(wallet);

        Wallet found = walletMapper.selectById(999_999L);
        assertThat(found.getBalance()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(found.getReserved()).isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void insertAndSelectLedgerEntry() {
        LedgerEntry entry = new LedgerEntry();
        entry.setUserId(999_999L);
        entry.setEntryType("GRANT");
        entry.setAmount(new BigDecimal("10"));
        entry.setIdemKey("grant:smoke-" + System.nanoTime());
        ledgerMapper.insert(entry);

        LedgerEntry found = ledgerMapper.selectById(entry.getId());
        assertThat(found.getAmount()).isEqualByComparingTo("10");
        assertThat(found.getIdemKey()).isEqualTo(entry.getIdemKey());
    }




}
