package com.apexbank.shared.redis;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class RedisStringStoreTest {

    private final StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);

    private final RedisStringStore redisStringStore = new RedisStringStore(redisTemplate);

    @Test
    void setRejectsInvalidKeys() {
        for (String key : new String[]{null, "", "   "}) {
            assertThatIllegalArgumentException()
                    .isThrownBy(() -> redisStringStore.set(
                            key, "value", Duration.ofMinutes(1)));
        }

        verifyNoInteractions(redisTemplate);
    }

    @Test
    void getRejectsInvalidKeys() {
        for (String key : new String[]{null, "", "   "}) {
            assertThatIllegalArgumentException()
                    .isThrownBy(() -> redisStringStore.get(key));
        }

        verifyNoInteractions(redisTemplate);
    }

    @Test
    void deleteRejectsInvalidKeys() {
        for (String key : new String[]{null, "", "   "}) {
            assertThatIllegalArgumentException()
                    .isThrownBy(() -> redisStringStore.delete(key));
        }

        verifyNoInteractions(redisTemplate);
    }

    @Test
    void setRejectsNullValue() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> redisStringStore.set(
                        "test-key", null, Duration.ofMinutes(1)));

        verifyNoInteractions(redisTemplate);
    }

    @Test
    void setRejectsInvalidTtl() {
        Duration[] invalidTtls = {
                null,
                Duration.ZERO,
                Duration.ofSeconds(-1),
                Duration.ofNanos(1)
        };

        for (Duration ttl : invalidTtls) {
            assertThatIllegalArgumentException()
                    .isThrownBy(() -> redisStringStore.set(
                            "test-key", "value", ttl));
        }

        verifyNoInteractions(redisTemplate);
    }
}