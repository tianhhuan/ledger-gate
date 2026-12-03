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

local function sub_floor_zero(left, right)
    if not at_least(left, right) then return '0' end
    local digits, borrow = {}, 0
    local i, j = #left, #right
    while i > 0 do
        local a = string.byte(left, i) - 48 - borrow
        local b = j > 0 and string.byte(right, j) - 48 or 0
        if a < b then
            a = a + 10
            borrow = 1
        else
            borrow = 0
        end
        digits[#digits + 1] = string.char(48 + (a - b))
        i, j = i - 1, j - 1
    end
    local res = string.reverse(table.concat(digits))
    res = string.gsub(res, '^0+', '')
    return res == '' and '0' or res
end

if ARGV[1] == '1' then
    local active = tonumber(redis.call('GET', KEYS[1]) or '0')
    if active <= 1 then
        redis.call('SET', KEYS[1], '0')
        redis.call('EXPIRE', KEYS[1], 86400)
    else
        redis.call('DECR', KEYS[1])
    end
end

local addFrozen = decimal(ARGV[2])
if addFrozen ~= '0' then
    redis.call('SET', KEYS[2], add(decimal(redis.call('GET', KEYS[2])), addFrozen))
    redis.call('EXPIRE', KEYS[2], 3888000)
end

local subFrozen = decimal(ARGV[3])
if subFrozen ~= '0' then
    redis.call('SET', KEYS[2], sub_floor_zero(decimal(redis.call('GET', KEYS[2])), subFrozen))
    redis.call('EXPIRE', KEYS[2], 3888000)
end

local billed = decimal(ARGV[4])
if billed ~= '0' then
    redis.call('SET', KEYS[3], add(decimal(redis.call('GET', KEYS[3])), billed))
    redis.call('EXPIRE', KEYS[3], 3888000)
    redis.call('SET', KEYS[4], add(decimal(redis.call('GET', KEYS[4])), billed))
    redis.call('SET', KEYS[5], add(decimal(redis.call('GET', KEYS[5])), billed))
    redis.call('EXPIRE', KEYS[5], 3888000)
end

return 'OK'
