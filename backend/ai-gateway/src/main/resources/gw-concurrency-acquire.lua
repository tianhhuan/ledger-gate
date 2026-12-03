local keyLimited = tonumber(ARGV[4]) > 0
local projectLimited = tonumber(ARGV[5]) > 0

if keyLimited then
    redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', ARGV[1])
    if redis.call('ZCARD', KEYS[1]) >= tonumber(ARGV[4]) then return 'KEY_LIMIT' end
end
if projectLimited then
    redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', ARGV[1])
    if redis.call('ZCARD', KEYS[2]) >= tonumber(ARGV[5]) then return 'PROJECT_LIMIT' end
end

local function acquire(key)
    redis.call('ZADD', key, ARGV[2], ARGV[3])
    redis.call('PEXPIRE', key, ARGV[6])
end

if keyLimited then acquire(KEYS[1]) end
if projectLimited then acquire(KEYS[2]) end
return 'OK'
