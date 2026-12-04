for _, key in ipairs(KEYS) do
    if key ~= '' then
        redis.call('ZREM', key, ARGV[1])
    end
end
return 'OK'
