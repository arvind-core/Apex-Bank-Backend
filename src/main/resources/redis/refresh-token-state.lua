-- Each key blocks exactly one signed token identifier until its original expiry.
local operation = ARGV[1]
local expiry = tonumber(ARGV[2])
if #KEYS ~= 1 or #ARGV ~= 2 or not expiry or expiry ~= math.floor(expiry)
    or (operation ~= "used" and operation ~= "revoked") then
    return -1
end

local now = redis.call("TIME")
if expiry <= tonumber(now[1]) * 1000 + math.floor(tonumber(now[2]) / 1000) then
    return 0
end

local existing = redis.call("GET", KEYS[1])
if existing then
    if (existing ~= "used" and existing ~= "revoked") or redis.call("PTTL", KEYS[1]) < 0 then
        return -1
    end
    if operation == "used" then
        return 0
    end
end

redis.call("SET", KEYS[1], operation, "PXAT", ARGV[2])
return 1
