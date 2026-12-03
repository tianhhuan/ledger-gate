local function decimal(value)
    if not value then return '0' end
    if not string.match(value, '^%d+$') then error('Invalid gateway counter') end
    local digits = string.gsub(value, '^0+', '')
    return digits == '' and '0' or digits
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

local billed = decimal(ARGV[1])
if billed ~= '0' then
    redis.call('SET', KEYS[1], add(decimal(redis.call('GET', KEYS[1])), billed))
    redis.call('EXPIRE', KEYS[1], 3888000)
    redis.call('SET', KEYS[2], add(decimal(redis.call('GET', KEYS[2])), billed))
    redis.call('SET', KEYS[3], add(decimal(redis.call('GET', KEYS[3])), billed))
    redis.call('EXPIRE', KEYS[3], 3888000)
end

local tpm = decimal(ARGV[2])
if tpm ~= '0' then
    redis.call('SET', KEYS[4], add(decimal(redis.call('GET', KEYS[4])), tpm))
    redis.call('EXPIRE', KEYS[4], 120)
end

return 'OK'
