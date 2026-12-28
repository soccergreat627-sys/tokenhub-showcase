package com.tokenhub.entity;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Data
@TableName("model_routes")
public class ModelRoute {
    @TableId
    private Long id;
    private Long modelId;
    private Long providerId;
    private String upstreamModel;
    private Integer priority;
    private BigDecimal costInputPerMillion;      // 进价，付给上游的；没填就是 null
    private BigDecimal costOutputPerMillion;
    private String status;
    @TableField(insertStrategy = FieldStrategy.NEVER, updateStrategy = FieldStrategy.NEVER)
    private LocalDateTime createdAt;
}