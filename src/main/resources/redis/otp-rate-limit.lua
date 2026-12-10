-- Return values:
--  1 = permitted
--  0 = rate limit exceeded
-- -1 = invalid counter state or arguments

local count = #KEYS

if count == 0 or #ARGV ~= count * 2 then
    return -1
end

local existing = {}
local exceeded = false

-- Validate every counter before changing any counter.
for i = 1, count do
    local limit = tonumber(ARGV[(i - 1) * 2 + 1])
    local window = tonumber(ARGV[(i - 1) * 2 + 2])

    if not limit
        or limit < 1
        or limit > 2147483647
        or limit ~= math.floor(limit)
        or not window
        or window < 1000
        or window > 86400000
        or window ~= math.floor(window) then
        return -1
    end

    local value = redis.call("GET", KEYS[i])

    if value then
        if not string.match(value, "^[1-9]%d*$")
            or string.len(value) > 10 then
            return -1
        end

        local current = tonumber(value)
        local ttl = redis.call("PTTL", KEYS[i])

        if not current
            or current > 2147483647
            or ttl < 0 then
            return -1
        end

        existing[i] = true

        if current >= limit then
            exceeded = true
        end
    else
        existing[i] = false
    end
end

-- Denied requests do not create counters,
-- consume additional quota or extend expiration.
if exceeded then
    return 0
end

-- Every applicable scope permitted the request.
for i = 1, count do
    if existing[i] then
        redis.call("INCR", KEYS[i])
    else
        local window = ARGV[(i - 1) * 2 + 2]

        redis.call(
            "SET",
            KEYS[i],
            "1",
            "PX",
            window
        )
    end
end

return 1
