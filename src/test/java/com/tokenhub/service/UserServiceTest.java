package com.tokenhub.service;

import com.tokenhub.common.BizException;
import com.tokenhub.entity.User;
import com.tokenhub.entity.Wallet;
import com.tokenhub.mapper.WalletMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@Transactional   // every test method is rolled back afterwards
class UserServiceTest {

    @Autowired UserService userService;
    @Autowired WalletMapper walletMapper;

    @Test
    void createAlsoCreatesWallet() {
        String name = "alice_" + System.nanoTime();

        User user = userService.create(name, null);          // role null -> default MEMBER

        assertThat(user.getId()).isNotNull();
        assertThat(user.getRole()).isEqualTo("MEMBER");
        assertThat(user.getStatus()).isEqualTo("ACTIVE");
        assertThat(user.getCreatedAt()).isNotNull();          // proves the re-read after insert

        Wallet wallet = walletMapper.selectById(user.getId());
        assertThat(wallet).isNotNull();                       // R1: wallet exists in the same transaction
        assertThat(wallet.getBalance()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(wallet.getReserved()).isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void duplicateUsernameIsConflict() {
        String name = "bob_" + System.nanoTime();
        userService.create(name, null);

        assertThatThrownBy(() -> userService.create(name, null))   // second time with the same name
                .isInstanceOf(BizException.class)
                .hasMessageContaining("already exists");
    }

    @Test
    void changeStatusOfUnknownUserIsNotFound() {
        assertThatThrownBy(() -> userService.changeStatus(999_999_999L, "DISABLED"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("not found");
    }

    @Test
    void changeStatusDisablesUser() {
        User user = userService.create("carol_" + System.nanoTime(), null);

        User updated = userService.changeStatus(user.getId(), "DISABLED");

        assertThat(updated.getStatus()).isEqualTo("DISABLED");
    }
}