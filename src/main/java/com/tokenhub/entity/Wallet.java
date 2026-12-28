package com.tokenhub.entity;


import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Data
@TableName("user_wallets")
public class Wallet {

    @TableId(type = IdType.INPUT)
    private Long userId;

    private BigDecimal balance;
    private BigDecimal reserved;
    @TableField(insertStrategy = FieldStrategy.NEVER, updateStrategy = FieldStrategy.NEVER)
    private LocalDateTime updatedAt;


}
