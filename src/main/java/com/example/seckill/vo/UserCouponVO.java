package com.example.seckill.vo;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 用户优惠券列表项。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class UserCouponVO {

    private String orderNo;
    private Long couponId;
    private BigDecimal faceValue;
    private Integer status;
    private String statusText;
    private LocalDateTime receivedAt;
}
