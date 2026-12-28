package com.tokenhub.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tokenhub.entity.User;

public interface UserMapper extends BaseMapper<User> {
    @org.apache.ibatis.annotations.Select("select id from users where role='ADMIN' and status='ACTIVE' order by id for update")
    java.util.List<Long> lockAdmins();

    @org.apache.ibatis.annotations.Select("""
            select u.id from users u join console_accounts a on a.user_id=u.id
            where u.role='ADMIN' and u.status='ACTIVE' order by u.id for update
            """)
    java.util.List<Long> lockConfiguredAdmins();

    @org.apache.ibatis.annotations.Update("update console_accounts set revision=revision+1 where user_id=#{id}")
    int invalidateSessions(@org.apache.ibatis.annotations.Param("id") long id);
}
