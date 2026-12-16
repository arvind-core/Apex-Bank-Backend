package com.apexbank.modules.card.infrastructure.security;

import com.apexbank.modules.configuration.domain.CreditCardPolicy;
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
    private static final String CREDIT_PREFIX = "apexbank:credit-card:pin-attempts:v1:";
    private static final DefaultRedisScript<Long> COUNTER = script();

    private final StringRedisTemplate redis;

    public void requireUnblocked(UUID cardId, DebitCardPolicy policy) {
        if (execute(PREFIX, cardId, policy.maxPinAttempts(), policy.pinBlockSeconds(), "CHECK") != 1) {
            throw blocked();
        }
    }

    public void rejectIncorrect(UUID cardId, DebitCardPolicy policy) {
        if (execute(PREFIX, cardId, policy.maxPinAttempts(), policy.pinBlockSeconds(), "FAILURE") != 1) {
            throw blocked();
        }
        throw new ApexBankException("INVALID_DEBIT_CARD_PIN", HttpStatus.FORBIDDEN, "The debit card PIN is incorrect.");
    }

    public void checkCreditPin(UUID cardId, CreditCardPolicy.Security policy) {
        if (execute(CREDIT_PREFIX, cardId, policy.maxPinAttempts(), policy.pinBlockSeconds(), "CHECK") != 1) {
            throw blocked();
        }
    }

    public void rejectIncorrectCreditPin(UUID cardId, CreditCardPolicy.Security policy) {
        if (execute(CREDIT_PREFIX, cardId, policy.maxPinAttempts(), policy.pinBlockSeconds(), "FAILURE") != 1) {
            throw blocked();
        }
        throw new ApexBankException("INVALID_CREDIT_CARD_PIN", HttpStatus.FORBIDDEN, "The credit card PIN is incorrect.");
    }

    private long execute(String prefix, UUID cardId, Integer attempts, Integer blockSeconds, String mode) {
        try {
            Long result = redis.execute(COUNTER, List.of(prefix + cardId), mode,
                    attempts.toString(), blockSeconds.toString());
            if (result != null && result >= 0 && result <= 2) {
                return result;
            }
        } catch (DataAccessException | IllegalStateException unavailable) {
            // An unavailable counter cannot authorize a PIN operation.
        }
        boolean credit = CREDIT_PREFIX.equals(prefix);
        String code = credit ? "CREDIT_CARD_PIN_UNAVAILABLE" : "DEBIT_CARD_PIN_UNAVAILABLE";
        String cardType = credit ? "Credit" : "Debit";
        throw new ApexBankException(code, HttpStatus.SERVICE_UNAVAILABLE, cardType + " card PIN verification is temporarily unavailable.");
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
