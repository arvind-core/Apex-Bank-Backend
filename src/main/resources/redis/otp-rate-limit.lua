-- Return values:
--  1 = permitted
--  0 = rate limit exceeded
--  2 = a failed PIN check started a temporary block
-- -1 = invalid counter state or arguments

local count = #KEYS

local mode = ARGV[count * 2 + 1]

if count == 0 or (#ARGV ~= count * 2 and (
        count ~= 1 or #ARGV ~= 3 or (mode ~= "CHECK" and mode ~= "FAILURE"))) then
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

if mode == "CHECK" then
    return 1
end

-- Every applicable scope permitted the request.
for i = 1, count do
    local window = ARGV[(i - 1) * 2 + 2]
    local updated = 1
    if existing[i] then
        updated = redis.call("INCR", KEYS[i])
    else
        redis.call("SET", KEYS[i], "1", "PX", window)
    end

    if mode == "FAILURE" and updated == tonumber(ARGV[1]) then
        redis.call("PEXPIRE", KEYS[i], window)
        return 2
    end
end

return 1
