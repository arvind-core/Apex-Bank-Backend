package com.apexbank.shared.redis;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Component
public class RedisStringStore {

    private static final DefaultRedisScript<Long> SET_UNTIL_IF_CURRENT = new DefaultRedisScript<>("""
            local current = redis.call('GET', KEYS[1])
            local deadline = tonumber(ARGV[1])
            local now = redis.call('TIME')
            if deadline <= tonumber(now[1]) * 1000 + math.floor(tonumber(now[2]) / 1000) then
                return 0
            end
            local previous = current and tonumber(string.match(current, '^(%d+)|'))
            if previous and previous > deadline and previous <= deadline + 86400000 then
                return 0
            end
            local expected = ARGV[1] .. '|' .. ARGV[2]
            if current == expected and redis.call('PEXPIRETIME', KEYS[1]) == deadline then
                return 0
            end
            redis.call('SET', KEYS[1], expected, 'PXAT', ARGV[1])
            return 1
            """, Long.class);

    private final StringRedisTemplate redisTemplate;

    public RedisStringStore(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    public void set(String key, String value, Duration ttl) {
        validateKey(key);

        if (value == null) {
            throw new IllegalArgumentException(
                    "Redis value must not be null");
        }

        if (ttl == null || ttl.compareTo(Duration.ofMillis(1)) < 0) {
            throw new IllegalArgumentException(
                    "Redis TTL must be at least 1 millisecond");
        }

        redisTemplate.opsForValue().set(key, value, ttl);
    }

    /** Values in this namespace carry an absolute deadline prefix. A late write cannot replace a newer value. */
    public void setUntilIfCurrent(String key, String value, Instant deadline) {
        validateKey(key);
        redisTemplate.execute(SET_UNTIL_IF_CURRENT, List.of(key), Long.toString(deadline.toEpochMilli()), value);
    }

    public Optional<String> get(String key) {
        validateKey(key);

        return Optional.ofNullable(
                redisTemplate.opsForValue().get(key)
        );
    }

    public void delete(String key) {
        validateKey(key);

        redisTemplate.delete(key);
    }

    private static void validateKey(String key) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException(
                    "Redis key must not be null or blank");
        }
    }
}