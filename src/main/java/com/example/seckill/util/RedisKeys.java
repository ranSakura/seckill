package com.example.seckill.util;

/**
 * Redis Key 统一定义，避免各模块拼写不一致。
 */
public final class RedisKeys {

    private static final String PREFIX = "seckill:";

    private RedisKeys() {
    }

    /** 活动库存：seckill:stock:{activityId}，值为剩余库存字符串。 */
    public static String stockKey(Long activityId) {
        return PREFIX + "stock:" + activityId;
    }

    /** 已参与用户集合：seckill:users:{activityId}，Set 结构，用于一人一单。 */
    public static String usersKey(Long activityId) {
        return PREFIX + "users:" + activityId;
    }

    /** 用户下单资格/订单映射：seckill:order:{activityId}:{userId}。 */
    public static String orderKey(Long activityId, Long userId) {
        return PREFIX + "order:" + activityId + ":" + userId;
    }

    /** 活动详情缓存：seckill:activity:{activityId}。 */
    public static String activityKey(Long activityId) {
        return PREFIX + "activity:" + activityId;
    }

    /** 活动不存在的空值缓存：seckill:null:activity:{activityId}，用于防缓存穿透。 */
    public static String nullActivityKey(Long activityId) {
        return PREFIX + "null:activity:" + activityId;
    }

    /** 回滚补偿幂等键：seckill:compensate:{orderNo}。 */
    public static String compensateKey(String orderNo) {
        return PREFIX + "compensate:" + orderNo;
    }
}
