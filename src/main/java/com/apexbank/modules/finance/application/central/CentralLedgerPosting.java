package com.apexbank.modules.finance.application.central;

import java.time.Clock;
import java.util.function.UnaryOperator;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.stream.Stream;
import java.util.Objects;
import java.util.UUID;

import com.apexbank.modules.finance.domain.ledger.BranchFinancialMovement;
import com.apexbank.modules.finance.domain.ledger.BranchFinancialPosition;
import com.apexbank.modules.finance.domain.ledger.CentralLedgerMovement;
import com.apexbank.modules.finance.domain.ledger.EntrySide;
import com.apexbank.modules.finance.domain.ledger.LedgerAccount;
import com.apexbank.modules.finance.domain.ledger.LedgerEntry;
import com.apexbank.modules.finance.domain.ledger.PostingLine;
import com.apexbank.modules.finance.domain.transaction.AccountOpeningFunding;
import com.apexbank.modules.finance.domain.transaction.FinancialTransaction;
import com.apexbank.modules.finance.domain.transaction.LoanOrigination;
import com.apexbank.modules.finance.domain.transaction.TransactionAccountEffect;
import com.apexbank.modules.finance.domain.transaction.TransactionParty;
import com.apexbank.modules.finance.infrastructure.persistence.LedgerAccountRepository;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.money.Money;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
class CentralLedgerPosting {
    private static final String ACCOUNT_OPENING_REASON = "Initial customer account funding";
    private static final String INSUFFICIENT_FUNDS = "INSUFFICIENT_CENTRAL_LEDGER_FUNDS";

    private final LedgerAccountRepository accounts;
    private final EntityManager records;
    private final Clock clock;

    CentralLedgerPosting(LedgerAccountRepository accounts, EntityManager records, Clock clock) {
        this.accounts = accounts;
        this.records = records;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    PostedInjection post(CapitalInjection instruction) {
        requireWritableTransaction();
        var locked = accounts.lockAccounts(List.of(LedgerAccount.CENTRAL_FUNDING, LedgerAccount.SYSTEM_CAPITAL));
        var central = requireAccount(locked, LedgerAccount.CENTRAL_FUNDING, LedgerAccount.Type.ASSET);
        var capital = requireAccount(locked, LedgerAccount.SYSTEM_CAPITAL, LedgerAccount.Type.EQUITY);
        var lines = List.of(new PostingLine(central, EntrySide.DEBIT, instruction.amount()),
                new PostingLine(capital, EntrySide.CREDIT, instruction.amount()));
        var event = recordPosting(FinancialTransaction.Type.CENTRAL_FUND_INJECTION, instruction.amount(),
                instruction.reason(), central, lines, postingTime(locked, clock.instant()));
        records.flush();
        return new PostedInjection(event.id(), event.reference(), event.previousBalance(), event.resultingBalance());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    AllocateInitialBranchFunds.Allocation allocate(UUID branchId, String branchName, Money amount, Instant openedAt) {
        requireWritableTransaction();
        var openingAccount = LedgerAccount.openBranchFunds(branchId, openedAt);
        records.persist(openingAccount);
        records.persist(BranchFinancialPosition.open(openingAccount, openedAt));
        records.flush();

        String fundingCode = openingAccount.code();
        var locked = accounts.lockAccounts(List.of(LedgerAccount.CENTRAL_FUNDING, fundingCode));
        var central = requireAccount(locked, LedgerAccount.CENTRAL_FUNDING, LedgerAccount.Type.ASSET);
        var branch = requireAccount(locked, fundingCode, LedgerAccount.Type.ASSET);
        if (central.balance().value().compareTo(amount.value()) < 0) {
            throw new ApexBankException("INSUFFICIENT_CENTRAL_LEDGER_FUNDS", HttpStatus.CONFLICT,
                    "Central Ledger funds are insufficient for the initial allocation.");
        }
        var lines = List.of(new PostingLine(central, EntrySide.CREDIT, amount),
                new PostingLine(branch, EntrySide.DEBIT, amount));
        var event = recordPosting(FinancialTransaction.Type.BRANCH_INITIAL_FUNDING, amount,
                "Initial branch funding", central, lines, postingTime(locked, clock.instant()));
        records.persist(new TransactionParty(event.transaction(), TransactionParty.Type.BRANCH,
                branchId.toString(), branchName));
        records.persist(new BranchFinancialMovement(event.id(), branchId,
                BranchFinancialMovement.PositionType.BRANCH_FUNDS, Money.ZERO, branch.balance()));
        records.flush();
        return new AllocateInitialBranchFunds.Allocation(event.id(), event.reference(), event.resultingBalance());
    }

    PostBranchFunding.Result fundBranch(UUID branchId, String branchName, Money amount, Instant requestedAt) {
        requireWritableTransaction();
        var position = lockPosition(branchId);
        String code = LedgerAccount.branchFundsCode(branchId);
        var locked = accounts.lockAccounts(List.of(LedgerAccount.CENTRAL_FUNDING, code));
        var central = requireAccount(locked, LedgerAccount.CENTRAL_FUNDING, LedgerAccount.Type.ASSET);
        var branch = requireAccount(locked, code, LedgerAccount.Type.ASSET);
        if (!position.fundingAccountId().equals(branch.id())) {
            throw positionUnavailable();
        }
        Instant now = postingTime(locked, latest(latest(clock.instant(), requestedAt), position.depositUpdatedAt()));
        var type = FinancialTransaction.Type.BRANCH_FUNDING_APPROVAL;
        String remark = "Branch funding request approval";
        boolean funded = central.balance().value().compareTo(amount.value()) >= 0;
        FinancialTransaction event;
        if (funded) {
            Money previous = branch.balance();
            var lines = List.of(new PostingLine(central, EntrySide.CREDIT, amount),
                    new PostingLine(branch, EntrySide.DEBIT, amount));
            event = recordPosting(type, amount, remark, central, lines, now).transaction();
            records.persist(new BranchFinancialMovement(event.id(), branchId,
                    BranchFinancialMovement.PositionType.BRANCH_FUNDS, previous, branch.balance()));
        } else {
            event = recordEvent(type, FinancialTransaction.Status.FAILED, amount, remark, INSUFFICIENT_FUNDS, central, now);
        }
        records.persist(new TransactionParty(event, TransactionParty.Type.BRANCH, branchId.toString(), branchName));
        records.flush();
        return new PostBranchFunding.Result(event.id(), event.reference(), now, funded);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    FundAccountOpening.Outcome fundOpening(FundAccountOpening.Instruction instruction, FundAccountOpening.NewAccount newAccount) {
        requireWritableTransaction();
        UUID branchId = instruction.branchId();
        Money amount = instruction.amount();
        var position = records.find(BranchFinancialPosition.class, branchId, LockModeType.PESSIMISTIC_WRITE);
        if (position == null) {
            throw positionUnavailable();
        }
        String backingCode = LedgerAccount.depositBackingCode(branchId);
        String liabilityCode = LedgerAccount.depositLiabilityCode(branchId);
        var locked = accounts.lockAccounts(List.of(LedgerAccount.CENTRAL_FUNDING, LedgerAccount.ACCOUNT_OPENING_EXPENSE,
                backingCode, liabilityCode));
        var central = requireAccount(locked, LedgerAccount.CENTRAL_FUNDING, LedgerAccount.Type.ASSET);
        Instant timestamp = postingTime(locked, latest(clock.instant(), position.depositUpdatedAt()));

        if (central.balance().value().compareTo(amount.value()) < 0) {
            var event = recordEvent(FinancialTransaction.Type.ACCOUNT_INITIAL_FUNDING, FinancialTransaction.Status.FAILED,
                    amount, ACCOUNT_OPENING_REASON, INSUFFICIENT_FUNDS, central, timestamp);
            recordOpeningContext(instruction, event, null);
            records.flush();
            return new FundAccountOpening.InsufficientFunds(event.id(), event.reference());
        }

        var expense = requireAccount(locked, LedgerAccount.ACCOUNT_OPENING_EXPENSE, LedgerAccount.Type.EXPENSE);
        Money previousDeposits = position.customerDepositPosition();
        var deposits = depositAccounts(locked, branchId, backingCode, liabilityCode, previousDeposits, timestamp);
        try {
            position.creditCustomerDeposits(amount, timestamp);
        } catch (IllegalArgumentException exception) {
            throw positionLimitExceeded();
        }

        var account = newAccount.openWithCredit(amount, timestamp);
        var lines = List.of(new PostingLine(central, EntrySide.CREDIT, amount),
                new PostingLine(deposits.backing(), EntrySide.DEBIT, amount),
                new PostingLine(expense, EntrySide.DEBIT, amount),
                new PostingLine(deposits.liability(), EntrySide.CREDIT, amount));
        var event = recordPosting(FinancialTransaction.Type.ACCOUNT_INITIAL_FUNDING, amount,
                ACCOUNT_OPENING_REASON, central, lines, timestamp);
        recordOpeningContext(instruction, event.transaction(), account.accountId());
        records.persist(new TransactionParty(event.transaction(), TransactionParty.Type.ACCOUNT,
                account.accountId().toString(), account.accountNumber()));
        records.persist(TransactionAccountEffect.openingCredit(event.id(), account.accountId(), amount));
        records.persist(new BranchFinancialMovement(event.id(), branchId,
                BranchFinancialMovement.PositionType.CUSTOMER_DEPOSIT_POSITION, previousDeposits,
                position.customerDepositPosition()));
        records.flush();
        return new FundAccountOpening.Funded(event.id(), event.reference(), account);
    }

    boolean canFundLoan(UUID branch, Money principal) {
        requireWritableTransaction();
        lockPosition(branch);
        String code = LedgerAccount.branchFundsCode(branch);
        var locked = accounts.lockAccounts(List.of(code));
        return requireAccount(locked, code, LedgerAccount.Type.ASSET).balance().value().compareTo(principal.value()) >= 0;
    }

    /** The caller holds the review, applicant and destination locks for the lifetime of this transaction. */
    LoanDisbursementPosting.Outcome postLoan(LoanDisbursementPosting.Instruction instruction, LoanDisbursementPosting.ApplyOrigination apply) {
        requireWritableTransaction();
        UUID branch = instruction.branchId();
        var position = lockPosition(branch);
        var destination = instruction.destination();
        var fee = instruction.fee();
        var principal = instruction.principal();
        Money net = Money.positive(principal.subtract(fee).value());
        String fundingCode = LedgerAccount.branchFundsCode(branch);
        String backingCode = LedgerAccount.depositBackingCode(branch);
        String liabilityCode = LedgerAccount.depositLiabilityCode(branch);
        var codes = new ArrayList<>(List.of(fundingCode, backingCode, liabilityCode, LedgerAccount.LOAN_RECEIVABLES));
        if (!fee.equals(Money.ZERO)) {
            codes.addAll(List.of(LedgerAccount.LOAN_FEE_BACKING, LedgerAccount.FEE_INCOME));
        }
        var locked = accounts.lockAccounts(codes);
        var funding = requireAccount(locked, fundingCode, LedgerAccount.Type.ASSET);
        Money previousFunds = funding.balance();
        if (previousFunds.value().compareTo(principal.value()) < 0) {
            return new LoanDisbursementPosting.InsufficientFunds();
        }
        Instant now = postingTime(locked, latest(latest(instruction.requestedAt(), clock.instant()), position.depositUpdatedAt()));
        Money previousDeposits = position.customerDepositPosition();
        Money updatedBalance;
        try {
            updatedBalance = destination.balance().add(net);
            previousDeposits.add(net);
        } catch (IllegalArgumentException overflow) {
            throw positionLimitExceeded();
        }
        var depositAccounts = depositAccounts(locked, branch, backingCode, liabilityCode, previousDeposits, now);
        var event = FinancialTransaction.loanDisbursement(instruction.loanId(), principal, fee, now);
        records.persist(event);
        records.flush();
        records.persist(new LoanOrigination(instruction.loanId(), instruction.applicationId(), event.id(),
                instruction.customerId(), branch, destination.accountId()));
        records.persist(new TransactionParty(event, TransactionParty.Type.LOAN, instruction.loanId().toString(), instruction.loanId().toString()));
        records.persist(new TransactionParty(event, TransactionParty.Type.BRANCH, branch.toString(), instruction.branchName()));
        records.persist(new TransactionParty(event, TransactionParty.Type.ACCOUNT, destination.accountId().toString(), destination.number()));
        var funded = new LoanDisbursementPosting.Funded(event.id(), event.reference(), now, net);
        apply.apply(funded);
        position.creditCustomerDeposits(net, now);
        records.persist(TransactionAccountEffect.transfer(event.id(), destination.accountId(), destination.balance(), updatedBalance));
        records.persist(new BranchFinancialMovement(event.id(), branch, BranchFinancialMovement.PositionType.BRANCH_FUNDS,
                previousFunds, previousFunds.subtract(principal)));
        records.persist(new BranchFinancialMovement(event.id(), branch, BranchFinancialMovement.PositionType.CUSTOMER_DEPOSIT_POSITION,
                previousDeposits, position.customerDepositPosition()));
        var lines = new ArrayList<>(List.of(
                new PostingLine(requireAccount(locked, LedgerAccount.LOAN_RECEIVABLES, LedgerAccount.Type.ASSET), EntrySide.DEBIT, principal),
                new PostingLine(funding, EntrySide.CREDIT, principal),
                new PostingLine(depositAccounts.backing(), EntrySide.DEBIT, net),
                new PostingLine(depositAccounts.liability(), EntrySide.CREDIT, net)));
        if (!fee.equals(Money.ZERO)) {
            lines.add(new PostingLine(requireAccount(locked, LedgerAccount.LOAN_FEE_BACKING, LedgerAccount.Type.ASSET), EntrySide.DEBIT, fee));
            lines.add(new PostingLine(requireAccount(locked, LedgerAccount.FEE_INCOME, LedgerAccount.Type.INCOME), EntrySide.CREDIT, fee));
        }
        postJournal(event, lines, now);
        records.flush();
        return funded;
    }

    BranchSettlement settleBranch(UUID source, String sourceName, UUID destination, String destinationName,
                                  Money deposits, Instant earliest) {
        requireWritableTransaction();
        var ordered = Stream.of(source, destination).sorted(Comparator.comparing(UUID::toString)).toList();
        var first = lockPosition(ordered.getFirst());
        var second = lockPosition(ordered.getLast());
        var from = source.equals(ordered.getFirst()) ? first : second;
        var to = source.equals(ordered.getFirst()) ? second : first;
        Money destinationBefore = to.customerDepositPosition();
        if (!from.customerDepositPosition().equals(deposits)) {
            throw positionUnavailable();
        }

        String sourceFunds = LedgerAccount.branchFundsCode(source);
        String destinationFunds = LedgerAccount.branchFundsCode(destination);
        String sourceBacking = LedgerAccount.depositBackingCode(source);
        String sourceLiability = LedgerAccount.depositLiabilityCode(source);
        String destinationBacking = LedgerAccount.depositBackingCode(destination);
        String destinationLiability = LedgerAccount.depositLiabilityCode(destination);
        var locked = accounts.lockAccounts(List.of(LedgerAccount.CENTRAL_FUNDING, LedgerAccount.LOAN_RECEIVABLES,
                sourceFunds, destinationFunds, sourceBacking, sourceLiability, destinationBacking, destinationLiability));
        var central = requireAccount(locked, LedgerAccount.CENTRAL_FUNDING, LedgerAccount.Type.ASSET);
        var receivables = requireAccount(locked, LedgerAccount.LOAN_RECEIVABLES, LedgerAccount.Type.ASSET);
        var funding = requireAccount(locked, sourceFunds, LedgerAccount.Type.ASSET);
        var receivingFunds = requireAccount(locked, destinationFunds, LedgerAccount.Type.ASSET);
        if (!from.fundingAccountId().equals(funding.id()) || !to.fundingAccountId().equals(receivingFunds.id())) {
            throw positionUnavailable();
        }

        Instant now = postingTime(locked, latest(earliest, latest(from.depositUpdatedAt(), to.depositUpdatedAt())));
        boolean moveDeposits = !deposits.equals(Money.ZERO);
        var sourceLedger = settlementDepositAccounts(locked, source, sourceBacking, sourceLiability, deposits, now, false);
        var destinationLedger = settlementDepositAccounts(locked, destination, destinationBacking, destinationLiability,
                destinationBefore, now, moveDeposits);
        Money funds = funding.balance();
        Money destinationAfter;
        Money centralBefore = central.balance();
        Money loanBalance = receivables.balance();
        try {
            destinationAfter = destinationBefore.add(deposits);
            centralBefore.add(funds);
        } catch (IllegalArgumentException overflow) {
            throw positionLimitExceeded();
        }

        UUID returnId = null;
        if (!funds.equals(Money.ZERO)) {
            var returned = recordPosting(FinancialTransaction.Type.BRANCH_FUNDS_RETURN, funds,
                    "Branch decommissioning funds return", central,
                    List.of(new PostingLine(central, EntrySide.DEBIT, funds),
                            new PostingLine(funding, EntrySide.CREDIT, funds)), now);
            returnId = returned.id();
            records.persist(new TransactionParty(returned.transaction(), TransactionParty.Type.BRANCH, source.toString(), sourceName));
            records.persist(new BranchFinancialMovement(returnId, source, BranchFinancialMovement.PositionType.BRANCH_FUNDS,
                    funds, funding.balance()));
            records.flush();
        }

        UUID depositsId = null;
        if (moveDeposits) {
            depositsId = UUID.randomUUID();
            var event = new FinancialTransaction(depositsId, "FT-" + depositsId,
                    FinancialTransaction.Type.BRANCH_DEPOSIT_CONSOLIDATION, FinancialTransaction.Status.SUCCESS,
                    deposits, now, now, null, null);
            records.persist(event);
            records.flush();
            records.persist(new TransactionParty(event, TransactionParty.Type.BRANCH, source.toString(), sourceName));
            records.persist(new TransactionParty(event, TransactionParty.Type.BRANCH, destination.toString(), destinationName));
            relocateDepositPositions(depositsId, source, destination, from, to, deposits, now);
            postJournal(event, depositRelocationLines(sourceLedger, destinationLedger, deposits), now);
            records.flush();
        }
        if (!funding.balance().equals(Money.ZERO) || !from.customerDepositPosition().equals(Money.ZERO)
                || !to.customerDepositPosition().equals(destinationAfter) || !central.balance().equals(centralBefore.add(funds))
                || !receivables.balance().equals(loanBalance)) {
            throw positionUnavailable();
        }
        return new BranchSettlement(returnId, depositsId, funds, deposits, centralBefore, central.balance(), destinationBefore,
                destinationAfter, loanBalance, now);
    }

    private DepositAccounts settlementDepositAccounts(List<LedgerAccount> locked, UUID branch, String backing,
                                                       String liability, Money balance, Instant now, boolean create) {
        if (!create && balance.equals(Money.ZERO) && locked.stream()
                .noneMatch(account -> account.code().equals(backing) || account.code().equals(liability))) {
            return null;
        }
        return depositAccounts(locked, branch, backing, liability, balance, now);
    }

    static List<PostingLine> depositRelocationLines(DepositAccounts source, DepositAccounts destination, Money amount) {
        return List.of(new PostingLine(source.liability(), EntrySide.DEBIT, amount),
                new PostingLine(source.backing(), EntrySide.CREDIT, amount),
                new PostingLine(destination.backing(), EntrySide.DEBIT, amount),
                new PostingLine(destination.liability(), EntrySide.CREDIT, amount));
    }

    record BranchSettlement(UUID fundsEvent, UUID depositsEvent, Money funds, Money deposits, Money centralBefore,
                            Money centralAfter, Money destinationBefore, Money destinationAfter, Money receivables, Instant at) {}

    BranchFinancialPosition lockPosition(UUID branch) {
        var position = records.find(BranchFinancialPosition.class, branch, LockModeType.PESSIMISTIC_WRITE);
        if (position == null) {
            throw positionUnavailable();
        }
        return position;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    UUID transfer(TransferFunds.Instruction instruction, Money fee, TransferFunds.AccountBalances accountBalances) {
        return postTransfer(instruction, fee, accountBalances, null, null);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    UUID transferReviewed(TransferFunds.Instruction instruction, Money fee, TransferFunds.AccountBalances accountBalances,
                          Runnable consumeReview) {
        return postTransfer(instruction, fee, accountBalances, null, consumeReview);
    }

    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = TransferFunds.ScheduledRejection.class)
    UUID transfer(TransferFunds.Instruction instruction, Money fee, TransferFunds.AccountBalances accountBalances,
                  UnaryOperator<TransferFunds.Instruction> beforePosting) {
        return postTransfer(instruction, fee, accountBalances, beforePosting, null);
    }

    private UUID postTransfer(TransferFunds.Instruction instruction, Money fee, TransferFunds.AccountBalances accountBalances,
                              UnaryOperator<TransferFunds.Instruction> beforePosting, Runnable consumeReview) {
        requireWritableTransaction();
        var source = instruction.source();
        var destination = instruction.destination();
        Money amount = instruction.amount();
        boolean chargesFee = !fee.equals(Money.ZERO);
        Money totalDebit;
        try {
            totalDebit = amount.add(fee);
        } catch (IllegalArgumentException overflow) {
            throw transferCapacityExceeded(beforePosting);
        }
        if (source.balance().value().compareTo(totalDebit.value()) < 0) {
            if (beforePosting != null) {
                instruction = beforePosting.apply(instruction);
            }
            if (consumeReview != null) {
                consumeReview.run();
            }
            return recordTransfer(instruction, FinancialTransaction.Status.FAILED, Money.ZERO, "INSUFFICIENT_FUNDS").id();
        }

        boolean crossBranch = !source.branchId().equals(destination.branchId());
        var positions = new LinkedHashMap<UUID, BranchFinancialPosition>();
        for (UUID branchId : Stream.of(source.branchId(), destination.branchId())
                .distinct().sorted(Comparator.comparing(UUID::toString)).toList()) {
            var position = records.find(BranchFinancialPosition.class, branchId, LockModeType.PESSIMISTIC_WRITE);
            if (position == null) {
                throw positionUnavailable();
            }
            positions.put(branchId, position);
        }
        var codes = new ArrayList<>(positions.keySet().stream().flatMap(branch -> Stream.of(
                LedgerAccount.depositBackingCode(branch), LedgerAccount.depositLiabilityCode(branch))).toList());
        if (chargesFee) {
            codes.addAll(List.of(LedgerAccount.TRANSFER_FEE_BACKING, LedgerAccount.FEE_INCOME));
        }
        var locked = accounts.lockAccounts(codes);
        var sourcePosition = positions.get(source.branchId());
        var destinationPosition = positions.get(destination.branchId());
        if (beforePosting != null) {
            instruction = beforePosting.apply(instruction);
            requireScheduledCapacity(instruction, fee, crossBranch, destinationPosition, locked);
        }
        if (consumeReview != null) {
            consumeReview.run();
        }
        Instant timestamp = postingTime(locked, latest(instruction.timestamp(),
                latest(sourcePosition.depositUpdatedAt(), destinationPosition.depositUpdatedAt())));
        Money beforeSource = sourcePosition.customerDepositPosition();
        Money beforeDestination = destinationPosition.customerDepositPosition();
        var sourceLedger = depositAccounts(locked, source.branchId(), LedgerAccount.depositBackingCode(source.branchId()),
                LedgerAccount.depositLiabilityCode(source.branchId()), beforeSource, timestamp);
        var destinationLedger = crossBranch
                ? depositAccounts(locked, destination.branchId(), LedgerAccount.depositBackingCode(destination.branchId()),
                        LedgerAccount.depositLiabilityCode(destination.branchId()), beforeDestination, timestamp)
                : sourceLedger;
        Money sourceDepositDecrease = crossBranch ? totalDebit : fee;
        var lines = new ArrayList<>(List.of(new PostingLine(sourceLedger.liability(), EntrySide.DEBIT, totalDebit),
                new PostingLine(destinationLedger.liability(), EntrySide.CREDIT, amount)));
        if (crossBranch || chargesFee) {
            lines.add(new PostingLine(sourceLedger.backing(), EntrySide.CREDIT, sourceDepositDecrease));
        }
        if (crossBranch) {
            lines.add(new PostingLine(destinationLedger.backing(), EntrySide.DEBIT, amount));
        }
        if (chargesFee) {
            var feeBacking = requireAccount(locked, LedgerAccount.TRANSFER_FEE_BACKING, LedgerAccount.Type.ASSET);
            var feeIncome = requireAccount(locked, LedgerAccount.FEE_INCOME, LedgerAccount.Type.INCOME);
            lines.add(new PostingLine(feeBacking, EntrySide.DEBIT, fee));
            lines.add(new PostingLine(feeIncome, EntrySide.CREDIT, fee));
        }

        Money debit = Money.ZERO.subtract(totalDebit);
        Money afterSource = source.balance().subtract(totalDebit);
        Money afterDestination;
        try {
            afterDestination = destination.balance().add(amount);
        } catch (IllegalArgumentException invalid) {
            throw positionLimitExceeded();
        }
        // Record the immutable event before inserting effects. This also flushes any new zero-balance ledger positions.
        var event = recordTransfer(instruction, FinancialTransaction.Status.SUCCESS, fee, null);
        if (crossBranch || chargesFee) {
            sourcePosition.debitCustomerDeposits(sourceDepositDecrease, timestamp);
            records.persist(new BranchFinancialMovement(event.id(), source.branchId(),
                    BranchFinancialMovement.PositionType.CUSTOMER_DEPOSIT_POSITION, beforeSource,
                    sourcePosition.customerDepositPosition()));
        }
        if (crossBranch) {
            try {
                destinationPosition.creditCustomerDeposits(amount, timestamp);
            } catch (IllegalArgumentException invalid) {
                throw positionLimitExceeded();
            }
            records.persist(new BranchFinancialMovement(event.id(), destination.branchId(),
                    BranchFinancialMovement.PositionType.CUSTOMER_DEPOSIT_POSITION, beforeDestination,
                    destinationPosition.customerDepositPosition()));
        }
        accountBalances.apply(debit, amount, timestamp);
        records.persist(TransactionAccountEffect.transfer(event.id(), source.accountId(), source.balance(), afterSource));
        records.persist(TransactionAccountEffect.transfer(event.id(), destination.accountId(), destination.balance(), afterDestination));
        postJournal(event, lines, timestamp);
        records.flush();
        return event.id();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    DebitCardPurchasePosting.Posted postDebitCardPurchase(DebitCardPurchasePosting.Instruction purchase,
                                                          DebitCardPurchasePosting.AccountDebit debit) {
        requireWritableTransaction();
        Money total;
        try {
            total = purchase.amount().add(purchase.fee());
        } catch (IllegalArgumentException overflow) {
            throw positionLimitExceeded();
        }
        if (purchase.balance().value().compareTo(total.value()) < 0) {
            throw new ApexBankException("INSUFFICIENT_FUNDS", HttpStatus.CONFLICT,
                    "The account cannot cover the purchase and applicable fee.");
        }

        UUID branch = purchase.branchId();
        var position = records.find(BranchFinancialPosition.class, branch, LockModeType.PESSIMISTIC_WRITE);
        if (position == null) {
            throw positionUnavailable();
        }
        String backing = LedgerAccount.depositBackingCode(branch);
        String liability = LedgerAccount.depositLiabilityCode(branch);
        var codes = new ArrayList<>(List.of(backing, liability, LedgerAccount.CARD_PURCHASE_BACKING,
                LedgerAccount.MERCHANT_SETTLEMENT_CLEARING));
        if (!purchase.fee().equals(Money.ZERO)) {
            codes.add(LedgerAccount.FEE_INCOME);
        }
        var locked = accounts.lockAccounts(codes);
        var beforeDeposits = position.customerDepositPosition();
        Instant now = postingTime(locked, latest(clock.instant(), position.depositUpdatedAt()));
        var deposits = depositAccounts(locked, branch, backing, liability, beforeDeposits, now);
        if (beforeDeposits.value().compareTo(total.value()) < 0) {
            throw positionUnavailable();
        }
        var merchant = requireAccount(locked, LedgerAccount.MERCHANT_SETTLEMENT_CLEARING, LedgerAccount.Type.LIABILITY);
        var purchaseBacking = requireAccount(locked, LedgerAccount.CARD_PURCHASE_BACKING, LedgerAccount.Type.ASSET);
        var lines = new ArrayList<>(List.of(new PostingLine(deposits.liability(), EntrySide.DEBIT, total),
                new PostingLine(merchant, EntrySide.CREDIT, purchase.amount()),
                new PostingLine(deposits.backing(), EntrySide.CREDIT, total),
                new PostingLine(purchaseBacking, EntrySide.DEBIT, total)));
        if (!purchase.fee().equals(Money.ZERO)) {
            var fees = requireAccount(locked, LedgerAccount.FEE_INCOME, LedgerAccount.Type.INCOME);
            lines.add(new PostingLine(fees, EntrySide.CREDIT, purchase.fee()));
        }

        debit.apply(total, now);
        UUID id = UUID.randomUUID();
        var event = FinancialTransaction.debitCardPurchase(id, purchase.cardId(), purchase.accountId(),
                purchase.merchantCategory(), purchase.international(), purchase.online(), purchase.amount(), purchase.fee(),
                purchase.feeRate(), now);
        records.persist(event);
        records.flush();
        var remaining = purchase.balance().subtract(total);
        position.debitCustomerDeposits(total, now);
        records.persist(new BranchFinancialMovement(id, branch, BranchFinancialMovement.PositionType.CUSTOMER_DEPOSIT_POSITION,
                beforeDeposits, position.customerDepositPosition()));
        records.persist(TransactionAccountEffect.transfer(id, purchase.accountId(), purchase.balance(), remaining));
        records.persist(new TransactionParty(event, TransactionParty.Type.DEBIT_CARD, purchase.cardId().toString(), purchase.maskedCard()));
        records.persist(new TransactionParty(event, TransactionParty.Type.ACCOUNT, purchase.accountId().toString(), purchase.accountNumber()));
        records.persist(new TransactionParty(event, TransactionParty.Type.EXTERNAL_MERCHANT, "SIMULATED", purchase.merchantName()));
        postJournal(event, lines, now);
        records.flush();
        return new DebitCardPurchasePosting.Posted(id, event.reference(), now, remaining);
    }

    CreditCardPurchasePosting.Posted postCreditCardPurchase(CreditCardPurchasePosting.Instruction purchase,
                                                              CreditCardPurchasePosting.ApplyPurchase apply) {
        requireWritableTransaction();
        Money total = purchase.amount().add(purchase.fee());
        Money newDebt = Money.nonnegative(total.subtract(purchase.creditApplied()).value());
        var codes = new ArrayList<String>();
        codes.add(LedgerAccount.MERCHANT_SETTLEMENT_CLEARING);
        if (!newDebt.equals(Money.ZERO)) {
            codes.add(LedgerAccount.CREDIT_CARD_RECEIVABLES);
        }
        if (!purchase.creditApplied().equals(Money.ZERO)) {
            codes.add(LedgerAccount.CUSTOMER_CREDIT_CARD_BALANCE_LIABILITY);
        }
        if (!purchase.fee().equals(Money.ZERO)) {
            codes.add(LedgerAccount.FEE_INCOME);
        }
        if (!purchase.rewardValue().equals(Money.ZERO)) {
            codes.add(LedgerAccount.REWARDS_EXPENSE);
            codes.add(LedgerAccount.REWARDS_LIABILITY);
        }
        var locked = accounts.lockAccounts(codes);
        var lines = new ArrayList<PostingLine>();
        lines.add(new PostingLine(requireAccount(locked, LedgerAccount.MERCHANT_SETTLEMENT_CLEARING, LedgerAccount.Type.LIABILITY),
                EntrySide.CREDIT, purchase.amount()));
        if (!newDebt.equals(Money.ZERO)) {
            lines.add(new PostingLine(requireAccount(locked, LedgerAccount.CREDIT_CARD_RECEIVABLES, LedgerAccount.Type.ASSET),
                    EntrySide.DEBIT, newDebt));
        }
        if (!purchase.creditApplied().equals(Money.ZERO)) {
            lines.add(new PostingLine(requireAccount(locked, LedgerAccount.CUSTOMER_CREDIT_CARD_BALANCE_LIABILITY,
                    LedgerAccount.Type.LIABILITY), EntrySide.DEBIT, purchase.creditApplied()));
        }
        if (!purchase.fee().equals(Money.ZERO)) {
            lines.add(new PostingLine(requireAccount(locked, LedgerAccount.FEE_INCOME, LedgerAccount.Type.INCOME),
                    EntrySide.CREDIT, purchase.fee()));
        }
        Instant now = postingTime(locked, clock.instant());
        apply.apply(total, now);
        var event = recordCreditCardPurchase(purchase, now, null);
        postJournal(event, lines, now);
        UUID rewardId = null;
        if (!purchase.rewardValue().equals(Money.ZERO)) {
            var reward = FinancialTransaction.creditCardActivity(FinancialTransaction.Type.CREDIT_CARD_REWARD_EARN,
                    purchase.cardId(), purchase.customerId(), purchase.cycleId(), purchase.rewardValue(),
                    null, null, null, null, now, null, null);
            records.persist(reward);
            records.flush();
            postJournal(reward, List.of(
                    new PostingLine(requireAccount(locked, LedgerAccount.REWARDS_EXPENSE, LedgerAccount.Type.EXPENSE),
                            EntrySide.DEBIT, purchase.rewardValue()),
                    new PostingLine(requireAccount(locked, LedgerAccount.REWARDS_LIABILITY, LedgerAccount.Type.LIABILITY),
                            EntrySide.CREDIT, purchase.rewardValue())), now);
            rewardId = reward.id();
        }
        records.flush();
        return new CreditCardPurchasePosting.Posted(event.id(), event.reference(), now, rewardId);
    }

    CreditCardPurchasePosting.Posted rejectCreditCardPurchase(CreditCardPurchasePosting.Instruction purchase, String failureCode) {
        requireWritableTransaction();
        var now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        var event = recordCreditCardPurchase(purchase, now, Objects.requireNonNull(failureCode));
        return new CreditCardPurchasePosting.Posted(event.id(), event.reference(), now, null);
    }

    private FinancialTransaction recordCreditCardPurchase(CreditCardPurchasePosting.Instruction purchase, Instant now,
                                                           String failureCode) {
        var event = FinancialTransaction.creditCardPurchase(UUID.randomUUID(), purchase.customerId(), purchase.cardId(),
                purchase.cycleId(), purchase.merchantCategory(), purchase.international(), purchase.online(), purchase.amount(),
                purchase.fee(), purchase.feeRate(), purchase.creditApplied(), now, failureCode);
        records.persist(event);
        records.flush();
        records.persist(new TransactionParty(event, TransactionParty.Type.CREDIT_CARD, purchase.cardId().toString(), purchase.maskedCard()));
        records.persist(new TransactionParty(event, TransactionParty.Type.EXTERNAL_MERCHANT, "SIMULATED", purchase.merchantName()));
        return event;
    }

    private static void requireScheduledCapacity(TransferFunds.Instruction instruction, Money fee, boolean crossBranch,
                                                 BranchFinancialPosition destination, List<LedgerAccount> locked) {
        try {
            instruction.destination().balance().add(instruction.amount());
            if (crossBranch) {
                destination.customerDepositPosition().add(instruction.amount());
            }
            if (!fee.equals(Money.ZERO)) {
                requireAccount(locked, LedgerAccount.TRANSFER_FEE_BACKING, LedgerAccount.Type.ASSET).balance().add(fee);
                requireAccount(locked, LedgerAccount.FEE_INCOME, LedgerAccount.Type.INCOME).balance().add(fee);
            }
        } catch (IllegalArgumentException overflow) {
            throw new TransferFunds.ScheduledRejection("FINANCIAL_POSITION_LIMIT_EXCEEDED");
        }
    }

    private static RuntimeException transferCapacityExceeded(UnaryOperator<TransferFunds.Instruction> beforePosting) {
        return beforePosting == null ? positionLimitExceeded()
                : new TransferFunds.ScheduledRejection("FINANCIAL_POSITION_LIMIT_EXCEEDED");
    }

    private FinancialTransaction recordTransfer(TransferFunds.Instruction instruction, FinancialTransaction.Status status,
                                                Money fee, String failureReason) {
        UUID id = UUID.randomUUID();
        var event = FinancialTransaction.transfer(id, "FT-" + id, status, instruction.method().name(), instruction.amount(),
                fee, instruction.timestamp(), instruction.remark(), failureReason);
        records.persist(event);
        records.flush();
        var source = instruction.source();
        var destination = instruction.destination();
        records.persist(TransactionParty.transferAccount(event, source.accountId(), source.customerId(),
                source.accountNumber(), source.ifsc(), source.holderName(), TransactionParty.TransferRole.SOURCE));
        records.persist(TransactionParty.transferAccount(event, destination.accountId(), destination.customerId(),
                destination.accountNumber(), destination.ifsc(), destination.holderName(), TransactionParty.TransferRole.DESTINATION));
        return event;
    }

    DepositAccounts depositAccounts(List<LedgerAccount> locked, UUID branchId, String backingCode,
                                             String liabilityCode, Money deposits, Instant timestamp) {
        if (deposits.equals(Money.ZERO) && locked.stream()
                .noneMatch(account -> account.code().equals(backingCode) || account.code().equals(liabilityCode))) {
            // The branch position lock serializes first use. New rows are already exclusive to this transaction.
            var backing = LedgerAccount.openDepositBacking(branchId, timestamp);
            var liability = LedgerAccount.openDepositLiability(branchId, timestamp);
            records.persist(backing);
            records.persist(liability);
            return new DepositAccounts(backing, liability);
        }

        var backing = requireAccount(locked, backingCode, LedgerAccount.Type.ASSET);
        var liability = requireAccount(locked, liabilityCode, LedgerAccount.Type.LIABILITY);
        if (!backing.balance().equals(deposits) || !liability.balance().equals(deposits)) {
            throw positionUnavailable();
        }
        return new DepositAccounts(backing, liability);
    }

    private void recordOpeningContext(FundAccountOpening.Instruction instruction, FinancialTransaction event, UUID accountId) {
        records.persist(new AccountOpeningFunding(event.id(), accountId, instruction.customerId(), instruction.branchId()));
        records.persist(new TransactionParty(event, TransactionParty.Type.BRANCH,
                instruction.branchId().toString(), instruction.branchName()));
    }

    private RecordedPosting recordPosting(FinancialTransaction.Type type, Money amount, String reason,
                                          LedgerAccount central, List<PostingLine> lines, Instant timestamp) {
        PostingLine.requireBalanced(lines);
        Money previousBalance = central.balance();
        applyEntries(lines, timestamp);
        var event = recordEvent(type, FinancialTransaction.Status.SUCCESS, amount, reason, null, central, timestamp);
        recordEntries(event, lines, timestamp);
        records.persist(new CentralLedgerMovement(event.id(), previousBalance, central.balance()));
        return new RecordedPosting(event, event.reference(), previousBalance, central.balance());
    }

    void postJournal(FinancialTransaction event, List<PostingLine> lines, Instant timestamp) {
        PostingLine.requireBalanced(lines);
        applyEntries(lines, timestamp);
        recordEntries(event, lines, timestamp);
    }

    private void recordEntries(FinancialTransaction event, List<PostingLine> lines, Instant timestamp) {
        for (PostingLine line : lines) {
            records.persist(new LedgerEntry(event.id(), line.account().id(), line.side(), line.amount(), timestamp));
        }
    }

    private FinancialTransaction recordEvent(FinancialTransaction.Type type, FinancialTransaction.Status status,
                                             Money amount, String reason, String failureReason,
                                             LedgerAccount central, Instant timestamp) {
        UUID id = UUID.randomUUID();
        var event = new FinancialTransaction(id, "FT-" + id, type, status, amount, timestamp, timestamp, reason, failureReason);
        records.persist(event);
        records.flush();
        records.persist(new TransactionParty(event, TransactionParty.Type.CENTRAL_LEDGER, central.code(), central.name()));
        return event;
    }

    List<LedgerAccount> lockPositions(List<String> codes) {
        requireWritableTransaction();
        return accounts.lockAccounts(codes);
    }

    void relocateDepositPositions(UUID event, UUID source, UUID destination, BranchFinancialPosition sourcePosition,
                                  BranchFinancialPosition destinationPosition, Money amount, Instant postedAt) {
        Money sourceBefore = sourcePosition.customerDepositPosition();
        Money destinationBefore = destinationPosition.customerDepositPosition();
        sourcePosition.debitCustomerDeposits(amount, postedAt);
        destinationPosition.creditCustomerDeposits(amount, postedAt);
        records.persist(new BranchFinancialMovement(event, source, BranchFinancialMovement.PositionType.CUSTOMER_DEPOSIT_POSITION,
                sourceBefore, sourcePosition.customerDepositPosition()));
        records.persist(new BranchFinancialMovement(event, destination, BranchFinancialMovement.PositionType.CUSTOMER_DEPOSIT_POSITION,
                destinationBefore, destinationPosition.customerDepositPosition()));
    }

    void decreaseCreditCardPaymentDeposits(BranchFinancialPosition branch, Money total, Instant now) {
        branch.debitCustomerDeposits(total, now);
    }

    void increaseCreditCardSettlementDeposits(BranchFinancialPosition branch, Money total, Instant now) {
        branch.creditCustomerDeposits(total, now);
    }

    static Instant postingTime(List<LedgerAccount> locked, Instant earliest) {
        Instant time = earliest.truncatedTo(ChronoUnit.MICROS);
        for (LedgerAccount account : locked) {
            time = latest(time, account.updatedAt());
        }
        return time;
    }

    static void requireWritableTransaction() {
        if (TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalTransactionStateException("Posting requires a writable transaction");
        }
    }

    private static void applyEntries(List<PostingLine> lines, Instant timestamp) {
        try {
            for (PostingLine line : lines) {
                line.account().applyPosting(line.side(), line.amount(), timestamp);
            }
        } catch (IllegalArgumentException exception) {
            throw positionLimitExceeded();
        }
    }

    static LedgerAccount requireAccount(List<LedgerAccount> accounts, String code, LedgerAccount.Type type) {
        return accounts.stream().filter(account -> account.code().equals(code) && account.canPost(type))
                .findFirst().orElseThrow(CentralLedgerPosting::positionUnavailable);
    }

    static ApexBankException positionUnavailable() {
        return new ApexBankException("FINANCIAL_OPERATION_FAILED", HttpStatus.CONFLICT,
                "The required financial position is unavailable.");
    }

    static ApexBankException positionLimitExceeded() {
        return new ApexBankException("FINANCIAL_OPERATION_FAILED", HttpStatus.CONFLICT,
                "The financial position would exceed supported limits.");
    }

    static Instant latest(Instant first, Instant second) {
        return first.isBefore(second) ? second : first;
    }

    record CapitalInjection(Money amount, String reason) {
        CapitalInjection {
            amount = Money.positive(amount.value());
            Objects.requireNonNull(reason);
            if (reason.isBlank() || reason.length() > 500) {
                throw new IllegalArgumentException("A valid posting reason is required");
            }
        }

        @Override
        public String toString() {
            return "CapitalInjection[REDACTED]";
        }
    }

    record PostedInjection(UUID transactionId, String reference, Money previousBalance, Money resultingBalance) {
    }

    record DepositAccounts(LedgerAccount backing, LedgerAccount liability) {}

    private record RecordedPosting(FinancialTransaction transaction, String reference,
                                   Money previousBalance, Money resultingBalance) {
        UUID id() {
            return transaction.id();
        }
    }
}
