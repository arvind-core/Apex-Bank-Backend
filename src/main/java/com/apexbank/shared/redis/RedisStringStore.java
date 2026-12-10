package com.apexbank.shared.redis;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;

@Component
public class RedisStringStore {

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