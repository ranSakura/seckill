-- 关单/库存回补的 Redis 幂等脚本：只回补库存，不恢复购买资格。
-- KEYS[1] = seckill:stock:{activityId}
-- KEYS[2] = seckill:compensate:{orderNo}（与预扣补偿共用幂等标记）
-- 返回：1 本次回补成功；0 幂等标记已存在；2 幂等标记已写入但库存键不存在
local stockKey = KEYS[1]
local compensateKey = KEYS[2]

if redis.call('EXISTS', compensateKey) == 1 then
    return 0
end
redis.call('SET', compensateKey, '1', 'EX', 86400)

if redis.call('EXISTS', stockKey) == 0 then
    return 2
end

redis.call('INCR', stockKey)
return 1
