-- MySQL has committed or rolled back before this script runs.
-- A previously confirmed winner can re-enter after a cache flush.
if ARGV[3] == 'COMMITTED' or ARGV[3] == 'DUPLICATE' then
  redis.call('sadd', KEYS[2], ARGV[1])
  redis.call('expire', KEYS[2], 691200)
end
if ARGV[3] ~= 'COMMITTED' and redis.call('hget', KEYS[1], ARGV[1]) == ARGV[2] then
  redis.call('hdel', KEYS[1], ARGV[1])
  redis.call('hincrby', KEYS[1], 'left', 1)
  return 1
end
return 0
