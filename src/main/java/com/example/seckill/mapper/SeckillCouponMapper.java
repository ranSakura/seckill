package com.example.seckill.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.seckill.entity.SeckillCoupon;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

/**
 * 秒杀优惠券 Mapper。
 */
public interface SeckillCouponMapper extends BaseMapper<SeckillCoupon> {

    /**
     * 数据库库存 CAS 扣减，作为 Redis 预扣之后的第二道防线。
     *
     * @return 受影响行数，0 表示库存不足
     */
    @Update("UPDATE t_seckill_coupon SET available_stock = available_stock - 1 " +
            "WHERE id = #{couponId} AND activity_id = #{activityId} AND available_stock >= 1")
    int decreaseStock(@Param("couponId") Long couponId, @Param("activityId") Long activityId);
}
