-- 单用户固定窗口限流（Lua 原子执行）
-- KEYS[1] = seckill:limit:user:{userId}:{epochSecond}
-- ARGV[1] = 每个窗口允许的最大请求数
-- ARGV[2] = 窗口 TTL 秒数（建议 2，覆盖自然秒边界）
-- 返回值：1 放行；0 限流

local current = redis.call('INCR', KEYS[1])
if current == 1 then
    redis.call('EXPIRE', KEYS[1], ARGV[2])
end
if current > tonumber(ARGV[1]) then
    return 0
end
return 1
