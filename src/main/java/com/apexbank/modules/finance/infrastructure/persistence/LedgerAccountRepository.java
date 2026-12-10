package com.apexbank.modules.finance.infrastructure.persistence;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.apexbank.modules.finance.domain.ledger.LedgerAccount;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

public interface LedgerAccountRepository extends Repository<LedgerAccount, UUID> {
    Optional<LedgerAccount> findByAccountCode(String code);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select account from LedgerAccount account where account.accountCode in :codes order by account.id")
    List<LedgerAccount> lockAccounts(Collection<String> codes);
}
