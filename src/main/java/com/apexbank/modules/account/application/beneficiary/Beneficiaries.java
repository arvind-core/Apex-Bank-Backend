package com.apexbank.modules.account.application.beneficiary;

import com.apexbank.modules.auth.application.challenge.OtpChallengeTiming;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.apexbank.modules.account.application.lifecycle.AccountExpiry;
import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.account.application.query.AccountViews.Recipient;
import com.apexbank.modules.account.domain.Account;
import com.apexbank.modules.account.infrastructure.persistence.AccountReadStore;
import com.apexbank.modules.account.infrastructure.persistence.AccountRepository;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.Challenge;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@RequiredArgsConstructor
public class Beneficiaries {
    private static final Duration COOLING = Duration.ofMinutes(30);
    private static final String SELECT = """
            SELECT b.id, b.recipient_account_id, b.nickname, b.usable_at, a.account_number, branch.ifsc, c.full_name
            FROM beneficiary b JOIN account a ON a.id = b.recipient_account_id
            JOIN branch ON branch.id = a.branch_id JOIN customer c ON c.id = a.customer_id
            WHERE b.customer_id = :customer
            """;

    private final AccountAccess access;
    private final AccountReadStore reads;
    private final AccountRepository accounts;
    private final AccountExpiry expiry;
    private final JdbcClient jdbc;
    private final ObjectProvider<CustomerAccountOtp> otp;
    private final BankConfigurationService configuration;
    private final AuditRecorder audit;
    private final PlatformTransactionManager transactions;

    public Verification verifyRecipient(AuthenticatedIdentity actor, String number, String ifsc, String ip) {
        var transaction = new TransactionTemplate(transactions);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        transaction.setReadOnly(true);
        var target = transaction.execute(tx -> {
            access.requireReadableCustomer(actor);
            UUID account = reads.locateByAccountNumber(number, ifsc).orElseThrow(Beneficiaries::recipientNotFound);
            Recipient recipient = reads.verifyRecipient(number, ifsc).orElseThrow(Beneficiaries::recipientIneligible);
            return new VerifiedTarget(account, recipient, reads.beneficiaryRoutingGeneration(account));
        });
        var challenge = otp().startBeneficiary(actor, target.accountId(), target.generation(), ip,
                () -> lockCurrentRouting(target.accountId()));
        return new Verification(challenge.challengeId(), challenge.challengeId(), target.recipient().accountNumber(),
                target.recipient().accountHolderName(), target.recipient().ifsc(), "VERIFIED", challenge.expiresAt(), challenge.timing());
    }

    public Challenge verifyOtp(AuthenticatedIdentity actor, UUID challenge, String code, String ip) {
        return otp().verifyBeneficiary(actor, challenge, code, ip, this::lockCurrentRouting);
    }

    @Transactional
    public Details create(AuthenticatedIdentity actor, UUID verificationId, UUID challengeId) {
        UUID customer = access.lockCustomer(actor);
        if (!verificationId.equals(challengeId)) {
            throw new ApexBankException("BENEFICIARY_OTP_REQUIRED", HttpStatus.FORBIDDEN,
                    "Verify the challenge issued for this recipient.");
        }
        var service = otp();
        var proof = service.readBeneficiary(actor, verificationId);
        var account = accounts.findByIdForUpdate(proof.accountId()).orElseThrow(Beneficiaries::recipientNotFound);
        Instant now = expiry.now();
        expiry.reconcile(account, now);
        if (account.getStatus() != Account.Status.ACTIVE) {
            throw recipientIneligible();
        }
        Recipient recipient = reads.transferIdentity(account.getId());
        if (!proof.generation().equals(reads.beneficiaryRoutingGeneration(account.getId()))) {
            throw new ApexBankException("BENEFICIARY_VERIFICATION_EXPIRED", HttpStatus.CONFLICT,
                    "Verify the recipient again after its branch changed.");
        }
        if (jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM beneficiary WHERE customer_id = :customer AND recipient_account_id = :recipient)
                """).param("customer", customer).param("recipient", account.getId()).query(Boolean.class).single()) {
            throw conflict("BENEFICIARY_ALREADY_EXISTS", "The recipient is already saved.");
        }
        if (count(customer) >= configuration.getMaxBeneficiaries()) {
            throw conflict("BENEFICIARY_LIMIT_EXCEEDED", "The configured beneficiary limit was reached.");
        }

        service.consumeBeneficiary(actor, proof, challengeId);
        UUID id = UUID.randomUUID();
        Instant usableAt = now.plus(COOLING);
        jdbc.sql("""
                INSERT INTO beneficiary (id, customer_id, recipient_account_id, created_at, usable_at, updated_at)
                VALUES (:id, :customer, :recipient, :time, :usable, :time)
                """).param("id", id).param("customer", customer).param("recipient", account.getId())
                .param("time", utc(now)).param("usable", utc(usableAt)).update();
        audit.recordActorEvent(actor.userId(), actor.role(), account.getBranchId(), "BENEFICIARY_CREATED",
                "BENEFICIARY", id.toString());
        return new Details(id, "COOLING", null, recipient, usableAt);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page list(AuthenticatedIdentity actor, int page, int pageSize) {
        UUID customer = access.requireReadableCustomer(actor);
        Instant now = expiry.now();
        long total = count(customer);
        var items = jdbc.sql(SELECT + " ORDER BY b.created_at DESC, b.id DESC LIMIT :limit OFFSET :offset")
                .param("customer", customer).param("limit", pageSize).param("offset", (long) page * pageSize)
                .query((row, index) -> details(row, now)).list();
        return new Page(items, page, pageSize, total, (total + pageSize - 1) / pageSize);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Details get(AuthenticatedIdentity actor, UUID id) {
        return details(access.requireReadableCustomer(actor), id, expiry.now());
    }

    @Transactional
    public Details rename(AuthenticatedIdentity actor, UUID id, String nickname) {
        UUID customer = access.lockCustomer(actor);
        Instant now = expiry.now();
        destination(customer, id, now);
        if (nickname != null && (nickname.isBlank() || nickname.length() > 80
                || nickname.codePoints().anyMatch(Character::isISOControl))) {
            throw new ApexBankException("BENEFICIARY_NICKNAME_NOT_ALLOWED", HttpStatus.BAD_REQUEST, "Invalid beneficiary nickname.");
        }
        jdbc.sql("UPDATE beneficiary SET nickname = :nickname, updated_at = greatest(updated_at, :now)"
                        + " WHERE customer_id = :customer AND id = :id")
                .param("nickname", nickname == null ? null : nickname.strip()).param("now", utc(now))
                .param("customer", customer).param("id", id).update();
        audit.recordActorEvent(actor.userId(), actor.role(), null, "BENEFICIARY_NICKNAME_UPDATED", "BENEFICIARY", id.toString());
        return details(customer, id, now);
    }

    @Transactional
    public void delete(AuthenticatedIdentity actor, UUID id) {
        UUID customer = access.lockCustomer(actor);
        if (jdbc.sql("DELETE FROM beneficiary WHERE customer_id = :customer AND id = :id")
                .param("customer", customer).param("id", id).update() == 0) {
            throw notFound();
        }
        audit.recordActorEvent(actor.userId(), actor.role(), null, "BENEFICIARY_DELETED", "BENEFICIARY", id.toString());
    }

    /** The caller holds the customer lock, so deletion cannot race a saved-recipient submission. */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID destination(UUID customer, UUID id, Instant now) {
        var saved = jdbc.sql("SELECT recipient_account_id, usable_at FROM beneficiary WHERE customer_id = :customer AND id = :id")
                .param("customer", customer).param("id", id).query((row, index) -> new Saved(
                        row.getObject("recipient_account_id", UUID.class),
                        row.getObject("usable_at", OffsetDateTime.class).toInstant())).optional().orElseThrow(Beneficiaries::notFound);
        if (now.isBefore(saved.usableAt())) {
            throw conflict("BENEFICIARY_COOLING", "The beneficiary is still cooling.");
        }
        return saved.accountId();
    }

    private String lockCurrentRouting(UUID accountId) {
        accounts.findByIdForUpdate(accountId).orElseThrow(Beneficiaries::recipientNotFound);
        return reads.beneficiaryRoutingGeneration(accountId);
    }

    private Details details(UUID customer, UUID id, Instant now) {
        return jdbc.sql(SELECT + " AND b.id = :id").param("customer", customer).param("id", id)
                .query((row, index) -> details(row, now)).optional().orElseThrow(Beneficiaries::notFound);
    }

    private static Details details(ResultSet row, Instant now) throws SQLException {
        Instant usable = row.getObject("usable_at", OffsetDateTime.class).toInstant();
        return new Details(row.getObject("id", UUID.class), now.isBefore(usable) ? "COOLING" : "USABLE",
                row.getString("nickname"), new Recipient(row.getString("account_number"), row.getString("ifsc"),
                row.getString("full_name")), usable);
    }

    private long count(UUID customer) {
        return jdbc.sql("SELECT count(*) FROM beneficiary WHERE customer_id = :customer")
                .param("customer", customer).query(Long.class).single();
    }

    private CustomerAccountOtp otp() {
        return Optional.ofNullable(otp.getIfAvailable()).orElseThrow(() ->
                new ApexBankException("OTP_POLICY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                        "Beneficiary verification is temporarily unavailable."));
    }

    private static OffsetDateTime utc(Instant time) {
        return time.atOffset(ZoneOffset.UTC);
    }

    private static ApexBankException notFound() {
        return new ApexBankException("BENEFICIARY_NOT_FOUND", HttpStatus.NOT_FOUND, "Beneficiary not found.");
    }

    private static ApexBankException recipientNotFound() {
        return new ApexBankException("RECIPIENT_ACCOUNT_NOT_FOUND", HttpStatus.NOT_FOUND, "Recipient account not found.");
    }

    private static ApexBankException recipientIneligible() {
        return new ApexBankException("RECIPIENT_ACCOUNT_NOT_ELIGIBLE", HttpStatus.UNPROCESSABLE_CONTENT,
                "The recipient account is unavailable.");
    }

    private static ApexBankException conflict(String code, String message) {
        return new ApexBankException(code, HttpStatus.CONFLICT, message);
    }

    public record Verification(UUID verificationId, UUID challengeId, String accountNumber, String accountHolderName,
                               String ifsc, String status, Instant expiresAt, @JsonUnwrapped OtpChallengeTiming timing) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Details(UUID beneficiaryId, String status, String nickname, Recipient recipient, Instant usableAt) {}

    public record Page(List<Details> items, int page, int pageSize, long totalElements, long totalPages) {}

    private record VerifiedTarget(UUID accountId, Recipient recipient, String generation) {}
    private record Saved(UUID accountId, Instant usableAt) {}
}
