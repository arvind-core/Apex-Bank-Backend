-- Compare database checkpoint timestamps. Idle recovery can lower the offset.
if ARGV[1] ~= '' then
    local previous = redis.call('GET', KEYS[1])
    local previous_version = previous and string.match(previous, '^(%d+):%d+$')
    local incoming_version = string.sub(ARGV[1], 1, 20)
    if not previous_version or #previous_version ~= 20 or previous_version <= incoming_version then
        redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
    end
end

-- An opaque marker points to the durable match; no token or chat identifier is cached.
for i = 2, #KEYS do
    redis.call('SET', KEYS[i], 'MATCHED', 'PXAT', ARGV[i + 1])
end
return #KEYS
