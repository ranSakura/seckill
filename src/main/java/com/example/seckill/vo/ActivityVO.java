package com.example.seckill.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 活动详情响应。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "活动与优惠券信息")
public class ActivityVO {

    @Schema(description = "活动ID", example = "1")
    private Long id;

    @Schema(description = "活动标题", example = "双十二秒杀专场")
    private String title;

    @Schema(description = "活动描述", example = "每日 10:00 限量开抢")
    private String description;

    @Schema(description = "活动开始时间", example = "2026-12-25 10:00:00")
    private LocalDateTime startTime;

    @Schema(description = "活动结束时间", example = "2026-12-25 12:00:00")
    private LocalDateTime endTime;

    @Schema(description = "活动状态：0 草稿，1 已发布，2 已结束", example = "1")
    private Integer status;

    @Schema(description = "活动状态描述", example = "已发布")
    private String statusText;

    @Schema(description = "优惠券ID", example = "1")
    private Long couponId;

    @Schema(description = "优惠券名称", example = "满 100 减 20 优惠券")
    private String couponName;

    @Schema(description = "优惠券面额（元）", example = "20.00")
    private BigDecimal faceValue;

    @Schema(description = "抢购价（元）", example = "0.00")
    private BigDecimal price;

    @Schema(description = "总库存", example = "100")
    private Integer totalStock;

    @Schema(description = "剩余库存；详情接口会以 Redis 中 seckill:stock:{id} 的实时值为准", example = "100")
    private Integer availableStock;
}
