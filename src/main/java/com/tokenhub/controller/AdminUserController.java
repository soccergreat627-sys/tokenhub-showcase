package com.tokenhub.controller;


import com.tokenhub.common.AuthContext;
import com.tokenhub.common.BizException;
import com.tokenhub.dto.CreateUserRequest;
import com.tokenhub.dto.UpdateStatusRequest;
import com.tokenhub.dto.UserResponse;
import com.tokenhub.entity.User;
import com.tokenhub.entity.Wallet;
import com.tokenhub.service.UserService;
import com.tokenhub.service.WalletService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/admin/users")
@RequiredArgsConstructor
public class AdminUserController {

    private final UserService userService;
    private final WalletService walletService;
    private final com.tokenhub.config.DemoMode mode;

    @PostMapping  // 创建用户信息
    public ResponseEntity<UserResponse> create(@Valid @RequestBody CreateUserRequest req){
        User user = userService.create(req.username(), req.role());
        Wallet wallet = walletService.get(user.getId());
        return ResponseEntity.status(HttpStatus.CREATED).body(UserResponse.from(user, wallet));
    }

    @GetMapping // 返回所有用户的信息
    public List<UserResponse> list(@RequestParam(defaultValue = "false") boolean includeFixtures){
        List<User> users = userService.list().stream()
                .filter(u -> includeFixtures || !mode.fixtureUser(u.getUsername())).toList();
        List<Long> idList = users.stream().map(User::getId).toList();
        Map<Long, Wallet> wallets = walletService.getByUserIds(idList);
        return users.stream().map(u -> UserResponse.from(u, wallets.get(u.getId()))).toList();
    }

    @PatchMapping("/{id}/status")  // 修改某个成员的状态
    public UserResponse changeStatus(@PathVariable Long id, @Valid @RequestBody UpdateStatusRequest req){
        if (id.equals(AuthContext.currentUserId())) {
            throw BizException.conflict("CANNOT_CHANGE_YOURSELF", "you cannot change your own status");
        }
        User user = userService.changeStatus(id, req.status());
        return UserResponse.from(user, walletService.get(id));
    }


}
