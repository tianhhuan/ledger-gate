local now = ARGV[1]
local expiresAt = ARGV[2]
local leaseId = ARGV[3]
local pexpireMs = ARGV[4]

for i, key in ipairs(KEYS) do
    local limit = tonumber(ARGV[4 + i])
    if limit ~= nil and limit > 0 then
        redis.call('ZREMRANGEBYSCORE', key, '-inf', now)
        if redis.call('ZCARD', key) >= limit then
            return tostring(i)
        end
    end
end

for i, key in ipairs(KEYS) do
    local limit = tonumber(ARGV[4 + i])
    if limit ~= nil and limit > 0 then
        redis.call('ZADD', key, expiresAt, leaseId)
        redis.call('PEXPIRE', key, pexpireMs)
    end
end

return 'OK'
