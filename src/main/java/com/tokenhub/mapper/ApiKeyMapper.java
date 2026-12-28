package com.tokenhub.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tokenhub.entity.ApiKey;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

public interface ApiKeyMapper extends BaseMapper<ApiKey> {

    @Update("""
            update api_keys k join users u on k.user_id=u.id set k.last_used_at = now(3)
            where k.id=#{id} and k.key_hash=#{hash} and k.status='ACTIVE' and u.status='ACTIVE'
              and binary u.role='MEMBER' and (k.expires_at is null or k.expires_at>now(3))
            """)
    int touchLastUsed(@Param("id") Long id, @Param("hash") String hash);

}
