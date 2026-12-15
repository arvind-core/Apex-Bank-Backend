package com.apexbank.modules.card.infrastructure.security;

import com.apexbank.modules.configuration.domain.DebitCardPolicy;
import com.apexbank.shared.exception.ApexBankException;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class DebitCardPinAttempts {
    private static final String PREFIX = "apexbank:debit-card:pin-attempts:v1:";
    private static final DefaultRedisScript<Long> COUNTER = script();

    private final StringRedisTemplate redis;

    public void requireUnblocked(UUID cardId, DebitCardPolicy policy) {
        if (execute(cardId, policy, "CHECK") != 1) {
            throw blocked();
        }
    }

    public void rejectIncorrect(UUID cardId, DebitCardPolicy policy) {
        if (execute(cardId, policy, "FAILURE") != 1) {
            throw blocked();
        }
        throw new ApexBankException("INVALID_DEBIT_CARD_PIN", HttpStatus.FORBIDDEN, "The debit card PIN is incorrect.");
    }

    private long execute(UUID cardId, DebitCardPolicy policy, String mode) {
        try {
            Long result = redis.execute(COUNTER, List.of(PREFIX + cardId), mode,
                    policy.maxPinAttempts().toString(), policy.pinBlockSeconds().toString());
            if (result != null && result >= 0 && result <= 2) {
                return result;
            }
        } catch (DataAccessException | IllegalStateException unavailable) {
            // An unavailable counter cannot authorize a PIN operation.
        }
        throw new ApexBankException("DEBIT_CARD_PIN_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Debit card PIN verification is temporarily unavailable.");
    }

    private static ApexBankException blocked() {
        return new ApexBankException("PIN_OPERATION_BLOCKED", HttpStatus.TOO_MANY_REQUESTS,
                "Debit card PIN operations are temporarily blocked.");
    }

    private static DefaultRedisScript<Long> script() {
        var script = new DefaultRedisScript<Long>();
        script.setLocation(new ClassPathResource("redis/debit-card-pin-attempts.lua"));
        script.setResultType(Long.class);
        return script;
    }
}
