-- KEYS 依次为失效版本键、详情缓存键、空值标记键。
-- 推进版本与删除缓存在同一次原子执行中完成，成功返回 1。
redis.call('INCR', KEYS[1])
redis.call('DEL', KEYS[2], KEYS[3])
return 1
