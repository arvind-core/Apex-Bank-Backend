-- 1 = allowed or failure counted below threshold
-- 0 = an existing block is still in effect
-- 2 = this failure starts a block
-- -1 = invalid counter, mode or policy

local mode = ARGV[1]
local threshold = tonumber(ARGV[2])
local seconds = tonumber(ARGV[3])
if #KEYS ~= 1 or #ARGV ~= 3 or (mode ~= "CHECK" and mode ~= "FAILURE")
        or not threshold or threshold < 1 or threshold > 10 or threshold ~= math.floor(threshold)
        or not seconds or seconds < 1 or seconds > 2147483647 or seconds ~= math.floor(seconds) then
    return -1
end

local key = KEYS[1]
local state = redis.call("GET", key)
local attempts = 0
if state then
    if redis.call("PTTL", key) < 0 then
        return -1
    end
    if state == "BLOCKED" then
        return 0
    end
    if not string.match(state, "^[1-9]$") then
        return -1
    end
    attempts = tonumber(state)
end

-- A policy reduction applies to the next operation and starts a fresh block.
if attempts >= threshold or (mode == "FAILURE" and attempts + 1 >= threshold) then
    redis.call("SET", key, "BLOCKED", "EX", seconds)
    return 2
end
if mode == "FAILURE" then
    if attempts == 0 then
        redis.call("SET", key, "1", "EX", seconds)
    else
        redis.call("INCR", key)
    end
end
return 1
