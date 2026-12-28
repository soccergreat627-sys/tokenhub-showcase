package com.tokenhub.entity;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 一次上游调用。一张请求单下面可能有好几行。 */
@Data
@TableName("upstream_attempts")
public class UpstreamAttempt {

    @TableId
    private Long id;

    private String attemptId;
    private String requestId;
    private Integer attemptNo;

    private Long routeId;
    private Long providerId;
    private String upstreamModel;
    private String cancellationMode;
    private String inputMeter;
    private BigDecimal quotedInput;
    private BigDecimal quotedOutput;

    private String state;
    private Integer httpStatus;
    private String errorType;
    private String errorMessage;

    private String providerResponseId;
    private Integer promptTokens;
    private Integer completionTokens;
    private BigDecimal cost;

    @TableField(insertStrategy = FieldStrategy.NEVER, updateStrategy = FieldStrategy.NEVER)
    private LocalDateTime startedAt;
    private LocalDateTime endedAt;
}
