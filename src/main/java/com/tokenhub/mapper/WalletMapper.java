package com.tokenhub.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tokenhub.entity.Wallet;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.math.BigDecimal;

public interface WalletMapper extends BaseMapper<Wallet> {



    @Update("update user_wallets set balance = balance + #{amount} where user_id = #{userId} and #{amount} > 0 and balance <= 999999999999.999999999999 - #{amount}")
    int addBalance(@Param("userId") Long userId, @Param("amount") BigDecimal amount);

    /** 预留：可用额度够才占住。返回 1 成功，0 余额不够。 */
    @Update("update user_wallets set reserved = reserved + #{hold} " +
            "where user_id = #{userId} and #{hold} >= 0 and balance - reserved >= #{hold}")
    int reserve(@Param("userId") Long userId, @Param("hold") BigDecimal hold);

    /** 结算前校验扣款、预留和余额。任一条件失败都不写钱包，由事务回滚。 */
    @Update("update user_wallets set balance = balance - #{charged}, reserved = reserved - #{hold} " +
            "where user_id = #{userId} and #{charged} between 0 and #{hold} and reserved >= #{hold} and balance >= reserved")
    int settle(@Param("userId") Long userId, @Param("hold") BigDecimal hold, @Param("charged") BigDecimal charged);

    /** 释放：预留原样退回，余额不动。 */
    @Update("update user_wallets set reserved = reserved - #{hold} where user_id = #{userId} and #{hold} between 0 and reserved")
    int release(@Param("userId") Long userId, @Param("hold") BigDecimal hold);

}
