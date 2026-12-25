package com.example.seckill.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 管理端活动库存/订单对账数据，用于验证 Redis、数据库与订单统计的一致性。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "活动库存与订单统计")
public class ActivityStatsVO {

    @Schema(description = "活动的总库存（优惠券快照）", example = "100")
    private Integer totalStock;

    @Schema(description = "数据库剩余库存（t_seckill_coupon.available_stock）", example = "0")
    private Integer dbStock;

    @Schema(description = "Redis 剩余库存（seckill:stock:{id}）；未预热或 Redis 不可用时为 null", example = "0")
    private Long redisStock;

    @Schema(description = "Redis 已购用户数（seckill:users:{id}）；Redis 不可用时为 null", example = "100")
    private Long redisUsers;

    @Schema(description = "订单总数", example = "100")
    private Long orderCount;

    @Schema(description = "待支付订单数", example = "100")
    private Long pendingCount;

    @Schema(description = "已支付订单数", example = "0")
    private Long paidCount;

    @Schema(description = "已关闭订单数", example = "0")
    private Long closedCount;

    @Schema(description = "数据库库存恒等式是否成立：totalStock == dbStock + pendingCount + paidCount", example = "true")
    private Boolean dbStockConsistent;

    @Schema(description = "Redis 库存是否等于数据库库存；Redis 不可用或未预热时为 null", example = "true")
    private Boolean redisStockConsistent;
}
