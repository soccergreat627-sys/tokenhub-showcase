-- 滑动窗口限流：看"从现在往前数一分钟"里，这把 key 已经来过几次。
-- KEYS[1] 这把 key 的窗口，一个有序集合：一次请求一个成员，分数是它来的时间（毫秒）
-- ARGV[1] 一分钟最多几次   ARGV[2] 窗口多长（毫秒）   ARGV[3] 这次请求的编号，保证成员不重复
local t = redis.call('TIME')                                   -- 用 Redis 的钟，几台网关不会各算各的
local now = t[1] * 1000 + math.floor(t[2] / 1000)

redis.call('ZREMRANGEBYSCORE', KEYS[1], 0, now - ARGV[2])      -- 1. 一分钟以前的，忘掉
local used = redis.call('ZCARD', KEYS[1])                      -- 2. 剩下的数一数

if used >= tonumber(ARGV[1]) then                              -- 3. 满了：不放行，告诉他还要等多久
  local oldest = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')
  return {0, 0, oldest[2] + ARGV[2] - now}                     --    等最早的那次滑出窗口，就空出一个位置
end

redis.call('ZADD', KEYS[1], now, ARGV[3])                      -- 4. 没满：把这次记进去，放行
redis.call('PEXPIRE', KEYS[1], ARGV[2])                        --    一分钟没人来，这个集合自己消失
return {1, ARGV[1] - used - 1, 0}
