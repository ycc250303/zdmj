-- KEYS[1] 为失效版本键，KEYS[2] 为详情或空值标记键。
-- ARGV 依次为读取前版本、缓存内容、有效秒数；版本变化返回 0，回填成功返回 1。
if (redis.call('GET', KEYS[1]) or '0') ~= ARGV[1] then
  return 0
end

redis.call('SET', KEYS[2], ARGV[2], 'EX', ARGV[3])
return 1
