package com.apexbank.modules.finance.api.central;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import jakarta.persistence.EntityManager;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

abstract class CentralLedgerHttpFixture {
    private static final String ACCESS_KEY = testKey();
    private static final String REFRESH_KEY = testKey();

    @Autowired MockMvc http;
    @Autowired JdbcClient jdbc;
    @Autowired PlatformTransactionManager transactions;
    @Autowired private EntityManager entityManager;
    @Autowired private TokenOperations tokens;

    @DynamicPropertySource
    static void configureTestJwt(DynamicPropertyRegistry properties) {
        properties.add("apexbank.auth.jwt.access-signing-key", () -> ACCESS_KEY);
        properties.add("apexbank.auth.jwt.refresh-signing-key", () -> REFRESH_KEY);
    }

    UUID admin() {
        return employee(UserRole.ADMIN);
    }

    UUID employee(UserRole role) {
        return new TransactionTemplate(transactions).execute(status -> {
            String label = UUID.randomUUID().toString().substring(0, 20);
            Instant now = Instant.now();
            var account = UserAccount.create("employee-" + label, "test-only-hash", role, now);
            entityManager.persist(account);
            entityManager.persist(Employee.create(account, label, "Ledger Test Employee", label + "@example.test", now));
            return account.getId();
        });
    }

    String bearer(UUID id, UserRole role) {
        return "Bearer " + tokens.issueAccessToken(id, role).tokenValue();
    }

    static String key() {
        return UUID.randomUUID().toString();
    }

    private static String testKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }
}
