package com.tokenhub.entity;


import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Data
@TableName("wallet_ledger")
public class LedgerEntry {

    @TableId
    private Long id;

    private Long userId;
    private String entryType;
    private BigDecimal amount;
    private String idemKey;
    private String note;
    private Long createdBy; // 存的是操作人的id
    @TableField(insertStrategy = FieldStrategy.NEVER, updateStrategy = FieldStrategy.NEVER)
    private LocalDateTime createdAt;



}
