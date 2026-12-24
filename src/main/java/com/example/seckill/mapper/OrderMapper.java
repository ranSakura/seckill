package com.example.seckill.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.seckill.entity.Order;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 订单 Mapper：查询、支付/关单状态机 CAS 与超时扫描。
 */
public interface OrderMapper extends BaseMapper<Order> {

    @Select("SELECT * FROM t_order WHERE order_no = #{orderNo} LIMIT 1")
    Order selectByOrderNo(@Param("orderNo") String orderNo);

    /**
     * 支付前锁定订单行（当前读），让同一订单的并发支付与关单串行化。
     */
    @Select("SELECT * FROM t_order WHERE order_no = #{orderNo} FOR UPDATE")
    Order selectByOrderNoForUpdate(@Param("orderNo") String orderNo);

    /**
     * 待支付订单 CAS 关闭；只有已到期且仍为待支付的订单才会被更新。
     *
     * @return 受影响行数，1 表示本次真正关闭，0 表示已支付/已关闭/尚未到期
     */
    @Update("UPDATE t_order SET status = 2, closed_at = #{now} " +
            "WHERE order_no = #{orderNo} AND status = 0 AND expire_at <= #{now}")
    int closeIfUnpaid(@Param("orderNo") String orderNo, @Param("now") LocalDateTime now);

    /**
     * 模拟支付 CAS：订单归属、待支付且在支付截止时间之前才更新成功。
     *
     * @return 受影响行数，1 表示本次支付成功，0 表示状态或时间条件已不满足
     */
    @Update("UPDATE t_order SET status = 1, paid_at = #{now} " +
            "WHERE order_no = #{orderNo} AND user_id = #{userId} AND status = 0 AND expire_at > #{now}")
    int payIfPending(@Param("orderNo") String orderNo, @Param("userId") Long userId,
                     @Param("now") LocalDateTime now);

    /**
     * 查询已超过兜底截止时间（expire_at <= deadline）的待支付订单。
     */
    @Select("SELECT * FROM t_order WHERE status = 0 AND expire_at <= #{deadline} " +
            "ORDER BY expire_at ASC, id ASC LIMIT #{limit}")
    List<Order> selectExpiredPending(@Param("deadline") LocalDateTime deadline, @Param("limit") int limit);
}
