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

    /**
     * 关单时数据库库存 CAS 回补，上限为 total_stock，避免异常重复回补超过总库存。
     *
     * @return 受影响行数，1 表示回补成功，0 表示库存已满或券不存在
     */
    @Update("UPDATE t_seckill_coupon SET available_stock = available_stock + 1 " +
            "WHERE id = #{couponId} AND activity_id = #{activityId} AND available_stock < total_stock")
    int increaseStock(@Param("couponId") Long couponId, @Param("activityId") Long activityId);

    /**
     * 管理端更新优惠券基础信息：只写名称、面额、价格等展示字段。
     * 显式白名单保证并发下单扣减的 available_stock 不会被管理端更新覆盖。
     */
    @Update("UPDATE t_seckill_coupon SET name = #{name}, face_value = #{faceValue}, " +
            "price = #{price}, updated_at = #{updatedAt} WHERE id = #{id}")
    int updateEditableFields(SeckillCoupon coupon);
}
