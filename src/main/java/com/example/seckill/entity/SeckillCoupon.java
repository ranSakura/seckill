package com.example.seckill.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 秒杀优惠券实体（1 个活动对应 1 张券）。
 */
@Data
@TableName("t_seckill_coupon")
public class SeckillCoupon {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long activityId;

    private String name;

    private BigDecimal faceValue;

    private BigDecimal price;

    private Integer totalStock;

    /** 可用库存：Redis 不可用时由数据库 CAS 扣减兜底。 */
    private Integer availableStock;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
