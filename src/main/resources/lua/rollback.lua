-- 秒杀预扣补偿脚本（幂等；消息最终无法落库时归还 Redis 库存与用户资格）
-- KEYS[1] = seckill:stock:{activityId}
-- KEYS[2] = seckill:users:{activityId}
-- KEYS[3] = seckill:order:{activityId}:{userId}
-- KEYS[4] = seckill:compensate:{orderNo}
-- KEYS[5] = seckill:queued:{orderNo}
-- ARGV[1] = userId
-- ARGV[2] = orderNo
-- 返回值：1 本次补偿生效；0 已补偿过/映射不匹配（幂等忽略）

-- 同一个 orderNo 只允许补偿一次；标记保存 1 天，覆盖消息重投窗口。
if redis.call('SET', KEYS[4], '1', 'NX', 'EX', 86400) == false then
    return 0
end

local mapping = redis.call('GET', KEYS[3])
if mapping ~= ARGV[2] then
    -- 映射已不存在或已指向另一个订单号，说明不是本次预扣，删除标记允许后续真实补偿。
    redis.call('DEL', KEYS[4])
    return 0
end

redis.call('DEL', KEYS[3])
redis.call('SREM', KEYS[2], ARGV[1])
redis.call('DEL', KEYS[5])
-- 幂等键存在不代表库存 Key 还存在；仅在库存 Key 存在时归还，避免回滚已过期的活动。
if redis.call('EXISTS', KEYS[1]) == 1 then
    redis.call('INCR', KEYS[1])
end
return 1
