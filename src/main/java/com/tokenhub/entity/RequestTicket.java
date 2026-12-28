package com.tokenhub.entity;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Data
@TableName("requests")
public class RequestTicket {

    @TableId
    private Long id;
    private String instanceId;
    private String slotId;
    private String stopRef;
    private String estimateRule;

    private String requestId;
    private Long userId;
    private Long apiKeyId;
    private Long modelId;
    private Long pricingId;
    private Integer inputBytes;
    private Integer maxOutputTokens;
    private Boolean isStream;
    private Boolean replayEnabled;
    private String idempotencyKey;
    private BigDecimal holdAmount;

    private Integer estPromptTokens;           // 我们估的输入
    private Integer deliveredTokens;           // 发给成员多少，我们数的
    private Integer billedInputTokens;        // 保守估算实收基数，旧单和上游报告单为空
    private Integer billedOutputTokens;
    private String usageSource;                // 按谁的数收的钱：REPORTED 上游报的 / ESTIMATED 我们数的

    private String state;
    private String stateReason;
    @TableField(insertStrategy = FieldStrategy.NEVER, updateStrategy = FieldStrategy.NEVER)
    private LocalDateTime createdAt;
    private LocalDateTime firstContentAt;      // 第一段字发给成员之前写下的。空 = 成员什么都没收到
    private LocalDateTime lastCheckpointAt;    // 最近一次记进度
    private LocalDateTime settleBy;
    private LocalDateTime finishedAt;
}
