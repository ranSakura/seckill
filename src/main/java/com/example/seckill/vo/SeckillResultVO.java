package com.example.seckill.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 抢购接口响应：请求已进入异步下单流程，订单此时尚未落库。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "抢购排队结果")
public class SeckillResultVO {

    @Schema(description = "订单号；重复请求返回同一订单号", example = "S2026122323010100000001")
    private String orderNo;

    @Schema(description = "当前状态，抢购接口固定返回 QUEUED", example = "QUEUED")
    private String status;
}
