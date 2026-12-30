package com.apexbank.modules.account.application.query;

import com.apexbank.modules.auth.application.session.CustomerRevealSession;
import com.apexbank.shared.security.AuthenticatedIdentity;
import org.springframework.transaction.annotation.Isolation;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class UpiPinStatus {
    private final AccountAccess access;
    private final CustomerRevealSession sessions;
    private final JdbcClient jdbc;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public boolean configured(AuthenticatedIdentity actor) {
        var customer = access.requireReadableCustomer(actor);
        sessions.requireCurrentForPinStatus(actor);
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM customer_upi_pin WHERE customer_id = :customer)")
                .param("customer", customer)
                .query(Boolean.class).single();
    }
}
