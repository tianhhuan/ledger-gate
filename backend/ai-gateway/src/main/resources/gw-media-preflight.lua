local function decimal(value)
    if not value then return '0' end
    if not string.match(value, '^%d+$') then error('Invalid gateway counter') end
    local digits = string.gsub(value, '^0+', '')
    return digits == '' and '0' or digits
end

local function at_least(left, right)
    if #left ~= #right then return #left > #right end
    return left >= right
end

local function add(left, right)
    local digits, carry = {}, 0
    local i, j = #left, #right
    while i > 0 or j > 0 or carry > 0 do
        local a = i > 0 and string.byte(left, i) - 48 or 0
        local b = j > 0 and string.byte(right, j) - 48 or 0
        local sum = a + b + carry
        digits[#digits + 1] = string.char(48 + sum % 10)
        carry = math.floor(sum / 10)
        i, j = i - 1, j - 1
    end
    return string.reverse(table.concat(digits))
end

if ARGV[6] == '1' then
    if (ARGV[3] ~= '-1' and not redis.call('GET', KEYS[3]))
       or (ARGV[4] ~= '-1' and not redis.call('GET', KEYS[4]))
       or (ARGV[5] ~= '-1' and (not redis.call('GET', KEYS[5]) or not redis.call('GET', KEYS[6]))) then
        return 'REHYDRATE'
    end
end

local codes = {'RPM_EXCEEDED', 'TPM_EXCEEDED', 'KEY_MONTHLY_QUOTA_EXCEEDED', 'KEY_TOTAL_QUOTA_EXCEEDED'}
for i, code in ipairs(codes) do
    if ARGV[i] ~= '-1' then
        local limit = decimal(ARGV[i])
        if limit == '0' or at_least(decimal(redis.call('GET', KEYS[i])), limit) then return code end
    end
end

if ARGV[7] ~= '-1' then
    local maxJobs = decimal(ARGV[7])
    if maxJobs == '0' or at_least(decimal(redis.call('GET', KEYS[7])), maxJobs) then
        return 'CONCURRENT_JOBS_EXCEEDED'
    end
end

if ARGV[5] ~= '-1' then
    local limit = decimal(ARGV[5])
    if limit == '0' or at_least(add(decimal(redis.call('GET', KEYS[5])),
                                   decimal(redis.call('GET', KEYS[6]))), limit) then
        return 'DEPT_BUDGET_EXCEEDED'
    end
end

redis.call('INCR', KEYS[1])
redis.call('EXPIRE', KEYS[1], 120)
redis.call('INCR', KEYS[7])
redis.call('EXPIRE', KEYS[7], 86400)
return 'ALLOWED'
