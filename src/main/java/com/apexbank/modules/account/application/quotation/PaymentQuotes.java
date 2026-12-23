package com.apexbank.modules.account.application.quotation;

import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.money.Money;
import com.apexbank.shared.time.DatabaseTime;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class PaymentQuotes {
    private static final Duration LIFETIME = Duration.ofMinutes(5);

    private final JdbcClient jdbc;
    private final DatabaseTime time;

    @Transactional(propagation = Propagation.MANDATORY)
    public Quote issue(UUID user, RequestFingerprint instruction, Money principal, Money fee, String recipientName,
                       Instant instructionDeadline) {
        BigDecimal totalDebit;
        try {
            totalDebit = principal.add(fee).value();
        } catch (IllegalArgumentException overflow) {
            throw new ApexBankException("TRANSFER_LIMIT_EXCEEDED", HttpStatus.CONFLICT,
                    "The total debit exceeds the supported range.");
        }
        UUID id = UUID.randomUUID();
        Instant now = time.now();
        Instant expiresAt = now.plus(LIFETIME);
        if (instructionDeadline != null && instructionDeadline.isBefore(expiresAt)) {
            expiresAt = instructionDeadline;
        }
        if (!expiresAt.isAfter(now)) {
            throw reviewRequired();
        }
        jdbc.sql("""
                INSERT INTO payment_quote (id, user_account_id, instruction_digest, expires_at)
                VALUES (:id, :user, :digest, :expiry)
                """).param("id", id).param("user", user).param("digest", digest(instruction, principal, fee))
                .param("expiry", utc(expiresAt)).update();
        return new Quote(id, principal.value(), fee.value(), totalDebit, recipientName, expiresAt);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void requireCurrent(UUID id, UUID user, RequestFingerprint instruction, Money principal, Money fee) {
        boolean matches = jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM payment_quote
                    WHERE id = :id AND user_account_id = :user AND instruction_digest = :digest
                      AND NOT used AND expires_at > clock_timestamp())
                """).param("id", id).param("user", user).param("digest", digest(instruction, principal, fee))
                .query(Boolean.class).single();
        if (!matches) {
            throw reviewRequired();
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void consume(UUID id, UUID user, RequestFingerprint instruction, Money principal, Money fee) {
        int updated = jdbc.sql("""
                UPDATE payment_quote SET used = TRUE
                WHERE id = :id AND user_account_id = :user AND instruction_digest = :digest
                  AND NOT used AND expires_at > clock_timestamp()
                """).param("id", id).param("user", user).param("digest", digest(instruction, principal, fee)).update();
        if (updated != 1) {
            throw reviewRequired();
        }
    }

    @Transactional
    public int removeExpiredBatch(Instant cutoff, int limit) {
        return jdbc.sql("""
                DELETE FROM payment_quote WHERE id IN (
                    SELECT id FROM payment_quote WHERE expires_at <= :cutoff
                    ORDER BY expires_at, id LIMIT :limit FOR UPDATE SKIP LOCKED
                )
                """).param("cutoff", utc(cutoff)).param("limit", limit).update();
    }

    public static RequestFingerprint forSubmission(RequestFingerprint instruction, UUID quoteId) {
        return quoteId == null ? instruction : RequestFingerprint.builder("QuotedPaymentSubmission")
                .text("instruction", instruction.digest()).uuid("quoteId", quoteId).build();
    }

    private static String digest(RequestFingerprint instruction, Money principal, Money fee) {
        return RequestFingerprint.builder("PaymentQuote")
                .text("instruction", instruction.digest()).decimal("principal", principal.value()).decimal("fee", fee.value())
                .build().digest();
    }

    private static OffsetDateTime utc(Instant time) {
        return time.atOffset(ZoneOffset.UTC);
    }

    private static ApexBankException reviewRequired() {
        return new ApexBankException("PAYMENT_QUOTE_REVIEW_REQUIRED", HttpStatus.CONFLICT,
                "Request a new payment quote and review it before submitting.");
    }

    public record Quote(UUID quoteId, BigDecimal principal, BigDecimal fee, BigDecimal totalDebit,
                        String recipientName, Instant expiresAt) {
        @Override
        public String toString() {
            return "PaymentQuote[REDACTED]";
        }
    }
}
