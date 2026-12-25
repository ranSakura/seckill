package com.example.seckill.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 管理端更新活动请求。
 *
 * <p>不包含 totalStock：库存只能通过发布初始化和下单/关单链路变化，
 * 避免管理端直接修改库存绕过 Redis 与订单一致性约束。</p>
 */
@Data
@Schema(description = "更新秒杀活动请求（不包含库存字段）")
public class UpdateActivityRequest {

    @NotBlank(message = "活动标题不能为空")
    @Size(max = 100, message = "活动标题不能超过 100 个字符")
    @Schema(description = "活动标题", example = "双十二秒杀专场")
    private String title;

    @Size(max = 500, message = "活动描述不能超过 500 个字符")
    @Schema(description = "活动描述", example = "每日 10:00 限量开抢")
    private String description;

    @NotNull(message = "开始时间不能为空")
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    @Schema(description = "活动开始时间", example = "2026-12-25 10:00:00")
    private LocalDateTime startTime;

    @NotNull(message = "结束时间不能为空")
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    @Schema(description = "活动结束时间", example = "2026-12-25 12:00:00")
    private LocalDateTime endTime;

    @NotBlank(message = "优惠券名称不能为空")
    @Size(max = 100, message = "优惠券名称不能超过 100 个字符")
    @Schema(description = "优惠券名称", example = "满 100 减 20 优惠券")
    private String couponName;

    @NotNull(message = "优惠券面额不能为空")
    @DecimalMin(value = "0.01", message = "优惠券面额必须大于 0")
    @Digits(integer = 8, fraction = 2, message = "优惠券面额最多 8 位整数、2 位小数")
    @Schema(description = "优惠券面额（元）", example = "20.00")
    private BigDecimal faceValue;

    @NotNull(message = "抢购价不能为空")
    @DecimalMin(value = "0.00", message = "抢购价不能小于 0")
    @Digits(integer = 8, fraction = 2, message = "抢购价最多 8 位整数、2 位小数")
    @Schema(description = "抢购价（元）", example = "0.00")
    private BigDecimal price;
}
