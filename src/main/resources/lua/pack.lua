-- Admission only. Keep previous winners out of new windows, even after two seconds.
-- SQL enforces both invariants independently of the cache.
if redis.call('sismember',KEYS[2],ARGV[1]) == 1 then return 0 end
if redis.call('exists', KEYS[1]) == 0 then
  if not ARGV[3] then return -1 end
  redis.call('hset', KEYS[1], 'left', ARGV[3])
  redis.call('pexpire', KEYS[1], 2000)
end
if redis.call('hexists', KEYS[1], ARGV[1]) == 1 then return 0 end
if tonumber(redis.call('hget', KEYS[1], 'left')) <= 0 then return 0 end
redis.call('hincrby', KEYS[1], 'left', -1)
-- A stale rollback must never return somebody else's slot in the next window.
redis.call('hset', KEYS[1], ARGV[1], ARGV[2])
return 1
