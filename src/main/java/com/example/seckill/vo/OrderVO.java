package com.example.seckill.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 订单查询响应。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "秒杀订单")
public class OrderVO {

    @Schema(description = "订单号", example = "S2026122323010100000001")
    private String orderNo;

    @Schema(description = "订单状态：QUEUED（排队中，尚未落库）/PENDING/PAID/CLOSED", example = "PENDING")
    private String status;

    @Schema(description = "订单状态描述", example = "待支付")
    private String statusText;

    @Schema(description = "活动ID", example = "1")
    private Long activityId;

    @Schema(description = "优惠券ID", example = "1")
    private Long couponId;

    @Schema(description = "抢购价快照（元）", example = "0.00")
    private BigDecimal amount;

    @Schema(description = "支付截止时间", example = "2026-12-23 23:30:00")
    private LocalDateTime expireAt;

    @Schema(description = "支付时间")
    private LocalDateTime paidAt;

    @Schema(description = "关闭时间")
    private LocalDateTime closedAt;

    @Schema(description = "创建时间")
    private LocalDateTime createdAt;
}
