-- 单用户滑动窗口限流（Lua 原子执行）
-- KEYS[1] = seckill:limit:user:{userId}（ZSET，member 为每次请求的唯一标识）
-- ARGV[1] = 窗口内允许的最大请求数
-- ARGV[2] = 窗口长度（毫秒）
-- ARGV[3] = 本次请求的唯一 member
-- ARGV[4] = ZSET 过期时间（毫秒，窗口长度 + 1 秒缓冲）
-- 返回值：1 放行；0 限流
--
-- 使用 Redis 服务端 TIME，避免多台应用服务器本地时钟不一致。
-- 被限流的请求不写入 ZSET，因此不会挤占后续窗口的配额。

local now = redis.call('TIME')
local nowMicros = tonumber(now[1]) * 1000000 + tonumber(now[2])
local windowStart = nowMicros - tonumber(ARGV[2]) * 1000

-- 清理窗口外的请求记录，只统计最近 window 毫秒内的请求
redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', windowStart)

if redis.call('ZCARD', KEYS[1]) >= tonumber(ARGV[1]) then
    return 0
end

redis.call('ZADD', KEYS[1], nowMicros, ARGV[3])
redis.call('PEXPIRE', KEYS[1], ARGV[4])
return 1
