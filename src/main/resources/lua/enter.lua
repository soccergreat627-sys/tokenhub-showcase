-- 一把 key 进门。先看手上没跑完的有几个，再看这一分钟来过几次，两样都没超才放行。一次做完，中间插不进别人。
-- KEYS[1] 正在跑的，有序集合：一个请求一个成员，分数是"最晚什么时候必须跑完"
-- KEYS[2] 这一分钟来过的，有序集合：一次请求一个成员，分数是来的时间
-- ARGV[1] 最多同时跑几个   ARGV[2] 一个请求最多跑多久（毫秒）
-- ARGV[3] 一分钟最多几次   ARGV[4] 窗口多长（毫秒）   ARGV[5] 这次请求的编号
local t = redis.call('TIME')
local now = t[1] * 1000 + math.floor(t[2] / 1000)

redis.call('ZREMRANGEBYSCORE', KEYS[1], 0, now)                -- 1. 早该跑完却没出来的，多半是网关当时死掉了，清掉
if redis.call('ZCARD', KEYS[1]) >= tonumber(ARGV[1]) then      -- 2. 手上没跑完的已经满了：不放行
  return {-1, 0, 0}
end

redis.call('ZREMRANGEBYSCORE', KEYS[2], 0, now - ARGV[4])      -- 3. 再看这一分钟，和 rate_limit.lua 一样
local used = redis.call('ZCARD', KEYS[2])
if used >= tonumber(ARGV[3]) then
  local oldest = redis.call('ZRANGE', KEYS[2], 0, 0, 'WITHSCORES')
  return {0, 0, oldest[2] + ARGV[4] - now}
end

redis.call('ZADD', KEYS[1], now + ARGV[2], ARGV[5])            -- 4. 都没超：两边各记一笔，放行
redis.call('PEXPIRE', KEYS[1], ARGV[2])                        --    跑完以后，Java 那边会把第一笔删掉
redis.call('ZADD', KEYS[2], now, ARGV[5])
redis.call('PEXPIRE', KEYS[2], ARGV[4])
return {1, ARGV[3] - used - 1, 0}
