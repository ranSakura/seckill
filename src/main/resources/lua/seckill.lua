-- 秒杀预扣脚本（原子执行：查重、校验库存、扣减、记录用户与订单映射）
-- KEYS[1] = seckill:stock:{activityId}
-- KEYS[2] = seckill:users:{activityId}
-- KEYS[3] = seckill:order:{activityId}:{userId}
-- ARGV[1] = userId
-- ARGV[2] = orderNo
-- ARGV[3] = 订单映射过期秒数（活动结束时间 + 1 天剩余秒数）
-- 返回值：0 成功；1 售罄；2 已抢购（幂等返回原订单）；3 库存未预热/格式异常

local stock = redis.call('GET', KEYS[1])
if not stock then
    if redis.call('SISMEMBER', KEYS[2], ARGV[1]) == 1 then
        return 2
    end
    return 3
end

local stockNum = tonumber(stock)
if not stockNum then
    return 3
end

-- 已购用户优先返回 2：即使库存已经为 0，也允许重复请求拿到原 orderNo。
if redis.call('SISMEMBER', KEYS[2], ARGV[1]) == 1 then
    return 2
end

if stockNum <= 0 then
    return 1
end

redis.call('DECR', KEYS[1])
redis.call('SADD', KEYS[2], ARGV[1])
-- 已购用户集合只在首次创建时设置 TTL，不在每次下单时刷新，
-- 避免个别用户映射已过期而集合仍保留长期资格。
if redis.call('TTL', KEYS[2]) < 0 then
    redis.call('EXPIRE', KEYS[2], ARGV[3])
end
redis.call('SET', KEYS[3], ARGV[2], 'EX', ARGV[3])
return 0
