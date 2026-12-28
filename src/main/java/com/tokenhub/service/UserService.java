package com.tokenhub.service;


import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.tokenhub.common.BizException;
import com.tokenhub.entity.User;
import com.tokenhub.entity.Wallet;
import com.tokenhub.mapper.UserMapper;
import com.tokenhub.mapper.WalletMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@RequiredArgsConstructor
public class UserService {

    private final UserMapper userMapper;
    private final WalletMapper walletMapper;
    private final ApiKeyAuthService authService;

    @Transactional // 创建用户信息
    public User create(String username, String role) {
        User user = new User();
        user.setUsername(username);
        user.setRole(role != null? role : "MEMBER");
        user.setStatus("ACTIVE");

        // 插入数据库
        try {
            userMapper.insert(user);
        } catch (DuplicateKeyException e) {
            throw BizException.conflict("USER_EXISTS", "username already exists: " + username);
        }
        // 第二个表
        Wallet wallet = new Wallet();
        wallet.setUserId(user.getId());
        walletMapper.insert(wallet);  //其他的balance 和 reserved 数据库那边已经设置默认0了
        return userMapper.selectById(user.getId());
    }


    public List<User> list(){ // 获取当前的用户
        return userMapper.selectList(new LambdaQueryWrapper<User>().orderByAsc(User::getId));
        // 加了一个排序 让列表更稳定
    }

    @Transactional // 改变某个用户的状态
    public User changeStatus(Long id, String status){
        User user = userMapper.selectById(id);
        if (user == null){
            throw BizException.notFound("USER_NOT_FOUND", "user " + id + " not found");
        }
        if ("DISABLED".equals(status) && "ADMIN".equals(user.getRole())) {
            var admins = userMapper.lockAdmins();
            var configured = userMapper.lockConfiguredAdmins();
            if ((admins.size() == 1 && admins.contains(id))
                    || (configured.size() == 1 && configured.contains(id))) {
                throw BizException.conflict("LAST_ADMIN", "必须保留一位可登录的管理员");
            }
        }
        user.setStatus(status);
        userMapper.updateById(user);
        if ("DISABLED".equals(status)) userMapper.invalidateSessions(id);
        authService.forget(id);                 // 他的 key 还缓存在 Redis 里，要跟着删，不然禁用了还能用一会儿
        return user;
    }


}




