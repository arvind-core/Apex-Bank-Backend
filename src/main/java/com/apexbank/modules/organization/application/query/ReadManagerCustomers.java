package com.apexbank.modules.organization.application.query;

import com.apexbank.modules.organization.application.management.ManagerBranchAccess;
import com.apexbank.modules.organization.application.query.ManagerCustomerViews.*;
import com.apexbank.modules.organization.application.query.OrganizationQueries.PageRequest;
import com.apexbank.modules.organization.application.query.OrganizationViews.Page;
import com.apexbank.modules.organization.infrastructure.persistence.ManagerCustomerReadStore;
import com.apexbank.modules.organization.infrastructure.persistence.ManagerWorkQueueReadStore;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.apexbank.shared.time.DatabaseTime;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class ReadManagerCustomers {
    private final ManagerBranchAccess branches;
    private final ManagerCustomerReadStore reads;
    private final ManagerWorkQueueReadStore queue;
    private final Clock clock;
    private final DatabaseTime databaseTime;

    public Page<Customer> list(AuthenticatedIdentity actor, UUID branch, String search, PageRequest page) {
        branches.requireAuthorizedBranch(actor, branch);
        return reads.customers(branch, search, page, clock.instant());
    }

    public Detail detail(AuthenticatedIdentity actor, UUID branch, UUID customer) {
        branches.requireAuthorizedBranch(actor, branch);
        Instant now = clock.instant();
        var summary = reads.customer(branch, customer, now).orElseThrow(ReadManagerCustomers::notFound);
        var pending = queue.forCustomer(branch, customer, now, databaseTime.now()).stream()
                .map(item -> new PendingReference(item.type().name(), item.requestId(), item.status(), item.detailPath())).toList();
        return new Detail(summary, reads.accounts(branch, customer, now), pending);
    }

    public Accounts accounts(AuthenticatedIdentity actor, UUID branch, UUID customer) {
        branches.requireAuthorizedBranch(actor, branch);
        var accounts = reads.accounts(branch, customer, clock.instant());
        if (accounts.isEmpty()) {
            throw notFound();
        }
        return new Accounts(accounts);
    }

    public Page<Activity> activity(AuthenticatedIdentity actor, UUID branch, ActivityQuery query) {
        branches.requireAuthorizedBranch(actor, branch);
        return reads.activity(branch, query);
    }

    public enum ActivityType {
        ACCOUNT_INITIAL_FUNDING, ACCOUNT_TRANSFER, DEBIT_CARD_PURCHASE, CREDIT_CARD_PAYMENT,
        CREDIT_CARD_CREDIT_SETTLEMENT, LOAN_DISBURSEMENT, LOAN_PAYMENT
    }

    public record ActivityQuery(UUID customerId, UUID accountId, ActivityType type, LocalDate from, LocalDate until,
                                PageRequest page) {}

    private static ApexBankException notFound() {
        return new ApexBankException("CUSTOMER_NOT_FOUND", HttpStatus.NOT_FOUND, "Customer not found.");
    }
}
