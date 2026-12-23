-- One sorted set per authenticated customer, with at most five live entries.
-- The clock and the check/charge both run on Redis.
local limit = 5
local window = 15 * 60 * 1000
local time = redis.call("TIME")
local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
local key = KEYS[1]

redis.call("ZREMRANGEBYSCORE", key, "-inf", now - window)
if redis.call("ZCARD", key) >= limit then
    return 0
end
redis.call("ZADD", key, now, ARGV[1])
redis.call("PEXPIRE", key, window)
return 1
