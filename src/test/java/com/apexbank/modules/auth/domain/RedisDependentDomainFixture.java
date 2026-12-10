package com.apexbank.modules.auth.domain;

import com.apexbank.shared.redis.RedisStringStore;
import org.springframework.data.redis.core.StringRedisTemplate;

public class RedisDependentDomainFixture {

    private RedisStringStore redisStringStore;

    private StringRedisTemplate redisTemplate;
}