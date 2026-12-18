ALTER TABLE loan
    DROP CONSTRAINT loan_status_check,
    DROP CONSTRAINT loan_check1,
    ADD COLUMN servicing_version BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN serviced_at TIMESTAMPTZ,
    ADD COLUMN closed_at TIMESTAMPTZ,
    ADD CONSTRAINT uk_loan_owner UNIQUE (id, customer_id),
    ADD CONSTRAINT chk_loan_servicing_state CHECK (
        outstanding_principal BETWEEN 0 AND principal
        AND servicing_version >= 0
        AND ((servicing_version = 0 AND serviced_at IS NULL AND outstanding_principal = principal)
            OR (servicing_version > 0 AND serviced_at IS NOT NULL AND isfinite(serviced_at) AND serviced_at >= originated_at))
        AND ((status = 'ACTIVE' AND outstanding_principal > 0 AND closed_at IS NULL)
            OR (status = 'CLOSED' AND outstanding_principal = 0 AND closed_at IS NOT NULL AND closed_at = serviced_at))
    );

ALTER TABLE loan_emi
    DROP CONSTRAINT loan_emi_status_check,
    DROP CONSTRAINT loan_emi_paid_at_check,
    ADD CONSTRAINT uk_emi_loan UNIQUE (id, loan_id),
    ADD CONSTRAINT chk_emi_servicing_state CHECK ((status = 'PENDING' AND paid_at IS NULL)
        OR (status = 'PAID' AND paid_at IS NOT NULL AND isfinite(paid_at)));

ALTER TABLE financial_transaction
    DROP CONSTRAINT chk_financial_transaction_type,
    DROP CONSTRAINT chk_financial_transaction_fee_amount,
    ADD CONSTRAINT chk_financial_transaction_type CHECK (
        transaction_type IN ('CENTRAL_FUND_INJECTION', 'BRANCH_INITIAL_FUNDING', 'ACCOUNT_INITIAL_FUNDING',
            'ACCOUNT_TRANSFER', 'DEBIT_CARD_PURCHASE', 'CREDIT_CARD_PURCHASE', 'CREDIT_CARD_PAYMENT', 'CREDIT_CARD_ASSESSMENT',
            'CREDIT_CARD_REWARD_EARN', 'CREDIT_CARD_REWARD_REDEEM', 'CREDIT_CARD_REWARD_EXPIRY',
            'CREDIT_CARD_CREDIT_SETTLEMENT', 'LOAN_DISBURSEMENT', 'LOAN_PAYMENT')),
    ADD CONSTRAINT chk_financial_transaction_fee_amount CHECK (
        fee_amount BETWEEN 0 AND 99999999999999999.99 AND fee_amount = trunc(fee_amount, 2)
        AND (transaction_type IN ('ACCOUNT_TRANSFER', 'DEBIT_CARD_PURCHASE', 'CREDIT_CARD_PURCHASE',
            'LOAN_DISBURSEMENT', 'LOAN_PAYMENT') AND status = 'SUCCESS' OR fee_amount = 0)),
    ADD CONSTRAINT chk_loan_payment_method CHECK (transaction_type <> 'LOAN_PAYMENT'
        OR (payment_method IS NOT NULL AND payment_method IN ('LOAN_EMI_DUE', 'LOAN_EMI_ADVANCE')));

CREATE UNIQUE INDEX uk_loan_repayment_transaction ON financial_transaction(recording_transaction_id)
    WHERE transaction_type = 'LOAN_PAYMENT';

CREATE TABLE loan_payment (
    financial_transaction_id UUID PRIMARY KEY REFERENCES financial_transaction(id),
    loan_id UUID NOT NULL,
    customer_id UUID NOT NULL,
    source_account_id UUID NOT NULL,
    source_branch_id UUID NOT NULL REFERENCES branch(id),
    servicing_branch_id UUID NOT NULL REFERENCES branch(id),
    principal NUMERIC(19,2) NOT NULL CHECK (principal BETWEEN 0.01 AND 10000000),
    interest NUMERIC(19,2) NOT NULL CHECK (interest >= 0 AND interest < 'NaN'::numeric),
    charges NUMERIC(19,2) NOT NULL CHECK (charges >= 0 AND charges < 'NaN'::numeric),
    proof_ref UUID NOT NULL UNIQUE,
    submission_digest VARCHAR(64) NOT NULL CHECK (submission_digest ~ '^[0-9a-f]{64}$'),
    FOREIGN KEY (loan_id, customer_id) REFERENCES loan(id, customer_id),
    FOREIGN KEY (source_account_id, customer_id) REFERENCES account(id, customer_id),
    UNIQUE (customer_id, submission_digest),
    UNIQUE (financial_transaction_id, loan_id)
);
CREATE INDEX ix_loan_payment_history ON loan_payment(loan_id, financial_transaction_id);

CREATE TABLE loan_payment_allocation (
    financial_transaction_id UUID NOT NULL,
    loan_id UUID NOT NULL,
    installment_id UUID PRIMARY KEY,
    principal NUMERIC(19,2) NOT NULL CHECK (principal BETWEEN 0.01 AND 10000000),
    interest NUMERIC(19,2) NOT NULL CHECK (interest >= 0 AND interest < 'NaN'::numeric),
    charges NUMERIC(19,2) NOT NULL CHECK (charges >= 0 AND charges < 'NaN'::numeric),
    FOREIGN KEY (financial_transaction_id, loan_id) REFERENCES loan_payment(financial_transaction_id, loan_id),
    FOREIGN KEY (installment_id, loan_id) REFERENCES loan_emi(id, loan_id)
);
CREATE INDEX ix_loan_allocations_payment ON loan_payment_allocation(financial_transaction_id);

CREATE TABLE loan_mandate_change (
    id UUID PRIMARY KEY,
    loan_id UUID NOT NULL,
    customer_id UUID NOT NULL,
    servicing_version BIGINT NOT NULL CHECK (servicing_version > 0),
    previous_account_id UUID NOT NULL,
    account_id UUID NOT NULL,
    changed_at TIMESTAMPTZ NOT NULL CHECK (isfinite(changed_at)),
    proof_ref UUID NOT NULL UNIQUE,
    submission_digest VARCHAR(64) NOT NULL CHECK (submission_digest ~ '^[0-9a-f]{64}$'),
    recording_transaction_id XID8 NOT NULL DEFAULT pg_current_xact_id(),
    FOREIGN KEY (loan_id, customer_id) REFERENCES loan(id, customer_id),
    FOREIGN KEY (previous_account_id, customer_id) REFERENCES account(id, customer_id),
    FOREIGN KEY (account_id, customer_id) REFERENCES account(id, customer_id),
    CHECK (previous_account_id <> account_id),
    UNIQUE (loan_id, servicing_version),
    UNIQUE (customer_id, submission_digest)
);

CREATE TRIGGER loan_payment_same_transaction BEFORE INSERT ON loan_payment
    FOR EACH ROW EXECUTE FUNCTION guard_financial_effect_insert();
CREATE TRIGGER loan_allocation_same_transaction BEFORE INSERT ON loan_payment_allocation
    FOR EACH ROW EXECUTE FUNCTION guard_financial_effect_insert();
CREATE TRIGGER immutable_loan_payment BEFORE UPDATE OR DELETE ON loan_payment
    FOR EACH ROW EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER permanent_loan_payment BEFORE TRUNCATE ON loan_payment
    FOR EACH STATEMENT EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER immutable_loan_allocation BEFORE UPDATE OR DELETE ON loan_payment_allocation
    FOR EACH ROW EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER permanent_loan_allocation BEFORE TRUNCATE ON loan_payment_allocation
    FOR EACH STATEMENT EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER immutable_loan_mandate_change BEFORE UPDATE OR DELETE ON loan_mandate_change
    FOR EACH ROW EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER permanent_loan_mandate_change BEFORE TRUNCATE ON loan_mandate_change
    FOR EACH STATEMENT EXECUTE FUNCTION reject_financial_history_mutation();

CREATE FUNCTION has_consumed_loan_proof(owner UUID, reference UUID, purpose_name TEXT, digest TEXT, occurred_at TIMESTAMPTZ)
RETURNS BOOLEAN LANGUAGE SQL AS $$
    SELECT EXISTS (SELECT FROM otp_challenge o JOIN customer c ON c.user_account_id = o.user_account_id
        WHERE c.id = owner AND o.challenge_reference = reference AND o.purpose = purpose_name AND o.status = 'CONSUMED'
            AND o.idempotency_key = digest AND o.consumed_at <= occurred_at)
$$;

CREATE FUNCTION guard_loan_servicing_update() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.status <> 'ACTIVE'
        OR (to_jsonb(NEW) - ARRAY['outstanding_principal', 'status', 'emi_payment_account_id', 'servicing_version', 'serviced_at', 'closed_at'])
            <> (to_jsonb(OLD) - ARRAY['outstanding_principal', 'status', 'emi_payment_account_id', 'servicing_version', 'serviced_at', 'closed_at'])
        OR NEW.servicing_version <> OLD.servicing_version + 1 OR NEW.serviced_at < OLD.serviced_at
        OR NEW.outstanding_principal > OLD.outstanding_principal THEN
        RAISE EXCEPTION 'Loan terms and terminal state are immutable' USING ERRCODE = '23514';
    END IF;
    IF NEW.emi_payment_account_id <> OLD.emi_payment_account_id THEN
        PERFORM 1 FROM account WHERE id = NEW.emi_payment_account_id AND status = 'ACTIVE' FOR UPDATE;
        IF NOT FOUND OR EXISTS (SELECT FROM account_closure_request WHERE account_id = NEW.emi_payment_account_id
                AND status = 'PENDING' AND valid_till > NEW.serviced_at)
            OR NEW.outstanding_principal <> OLD.outstanding_principal
            OR NOT EXISTS (SELECT FROM loan_mandate_change m WHERE m.loan_id = NEW.id AND m.servicing_version = NEW.servicing_version
                AND m.previous_account_id = OLD.emi_payment_account_id AND m.account_id = NEW.emi_payment_account_id
                AND m.changed_at = NEW.serviced_at AND m.recording_transaction_id = pg_current_xact_id()) THEN
            RAISE EXCEPTION 'An active loan requires an authorized and eligible payment account replacement' USING ERRCODE = '23514';
        END IF;
    ELSIF NEW.outstanding_principal = OLD.outstanding_principal
        OR NOT EXISTS (SELECT FROM loan_payment p JOIN financial_transaction f ON f.id = p.financial_transaction_id
            WHERE p.loan_id = NEW.id AND f.status = 'SUCCESS' AND f.transaction_type = 'LOAN_PAYMENT'
                AND f.recording_transaction_id = pg_current_xact_id() AND f.transaction_at = NEW.serviced_at
                AND p.principal = OLD.outstanding_principal - NEW.outstanding_principal) THEN
        RAISE EXCEPTION 'Loan principal changes require the matching repayment' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

DROP TRIGGER immutable_loan_terms ON loan;
CREATE TRIGGER immutable_loan_terms BEFORE DELETE ON loan
    FOR EACH ROW EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER guard_loan_servicing_update BEFORE UPDATE ON loan
    FOR EACH ROW EXECUTE FUNCTION guard_loan_servicing_update();

CREATE FUNCTION validate_loan_mandate_change() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.recording_transaction_id <> pg_current_xact_id()
        OR NOT has_consumed_loan_proof(NEW.customer_id, NEW.proof_ref, 'CUSTOMER_LOAN_PAYMENT_ACCOUNT',
            NEW.submission_digest, NEW.changed_at)
        OR NOT EXISTS (SELECT FROM loan WHERE id = NEW.loan_id AND servicing_version = NEW.servicing_version
            AND status = 'ACTIVE' AND emi_payment_account_id = NEW.account_id AND serviced_at = NEW.changed_at)
        OR NOT EXISTS (SELECT FROM audit_log WHERE action = 'LOAN_PAYMENT_ACCOUNT_CHANGED'
            AND entity_type = 'LOAN_MANDATE_CHANGE' AND entity_id = NEW.id::text) THEN
        RAISE EXCEPTION 'Loan mandate change requires its authorized transition and audit' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE CONSTRAINT TRIGGER validate_loan_mandate_change AFTER INSERT ON loan_mandate_change
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION validate_loan_mandate_change();

CREATE FUNCTION guard_loan_installment_update() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.status <> 'PENDING' OR NEW.status <> 'PAID'
        OR (to_jsonb(NEW) - ARRAY['status', 'paid_at']) <> (to_jsonb(OLD) - ARRAY['status', 'paid_at'])
        OR NOT EXISTS (SELECT FROM loan_payment_allocation a JOIN financial_transaction f ON f.id = a.financial_transaction_id
            WHERE a.installment_id = NEW.id AND f.transaction_type = 'LOAN_PAYMENT' AND f.status = 'SUCCESS'
                AND f.recording_transaction_id = pg_current_xact_id() AND f.transaction_at = NEW.paid_at) THEN
        RAISE EXCEPTION 'EMI terms are immutable and settlement requires its financial allocation' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
DROP TRIGGER immutable_loan_schedule ON loan_emi;
CREATE TRIGGER immutable_loan_schedule BEFORE DELETE ON loan_emi
    FOR EACH ROW EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER guard_loan_installment_update BEFORE UPDATE ON loan_emi
    FOR EACH ROW EXECUTE FUNCTION guard_loan_installment_update();

ALTER TABLE ledger_account ADD CONSTRAINT chk_loan_interest_income CHECK (account_code <> 'LOAN_INTEREST_INCOME'
    OR (account_type = 'INCOME' AND branch_id IS NULL AND balance >= 0));
INSERT INTO ledger_account (id, account_code, account_name, account_type, status, balance, created_at, updated_at)
VALUES (gen_random_uuid(), 'LOAN_INTEREST_INCOME', 'Loan Interest Income', 'INCOME', 'ACTIVE', 0, now(), now());
CREATE TRIGGER protect_new_loan_interest_income BEFORE INSERT ON ledger_account
    FOR EACH ROW WHEN (NEW.account_code = 'LOAN_INTEREST_INCOME') EXECUTE FUNCTION protect_loan_ledger_account();
CREATE TRIGGER retain_loan_interest_income BEFORE DELETE ON ledger_account
    FOR EACH ROW WHEN (OLD.account_code = 'LOAN_INTEREST_INCOME') EXECUTE FUNCTION protect_loan_ledger_account();

CREATE OR REPLACE FUNCTION validate_loan_ledger_delta() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    loan_event UUID;
BEGIN
    SELECT id INTO loan_event FROM financial_transaction WHERE recording_transaction_id = pg_current_xact_id()
        AND transaction_type IN ('LOAN_DISBURSEMENT', 'LOAN_PAYMENT') AND status = 'SUCCESS';
    IF loan_event IS NOT NULL OR NEW.account_code IN ('LOAN_RECEIVABLES', 'LOAN_FEE_BACKING', 'LOAN_INTEREST_INCOME') THEN
        IF OLD.balance_change_transaction_id = pg_current_xact_id() OR NOT EXISTS (
            SELECT FROM ledger_entry WHERE financial_transaction_id = loan_event AND ledger_account_id = NEW.id
                AND NEW.balance - OLD.balance = CASE
                    WHEN (NEW.account_type IN ('ASSET', 'EXPENSE')) = (entry_type = 'DEBIT') THEN amount
                    ELSE -amount END
        ) THEN
            RAISE EXCEPTION 'Loan ledger balance changes require matching financial entries' USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION guard_dedicated_loan_entry() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT FROM ledger_account a CROSS JOIN financial_transaction f
        WHERE a.id = NEW.ledger_account_id AND f.id = NEW.financial_transaction_id AND (
            a.account_code = 'LOAN_RECEIVABLES' AND f.transaction_type NOT IN ('LOAN_DISBURSEMENT', 'LOAN_PAYMENT')
            OR a.account_code = 'LOAN_FEE_BACKING' AND f.transaction_type <> 'LOAN_DISBURSEMENT'
            OR a.account_code = 'LOAN_INTEREST_INCOME' AND f.transaction_type <> 'LOAN_PAYMENT'
        )) THEN
        RAISE EXCEPTION 'This ledger position requires a loan event' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER guard_dedicated_loan_ledger_entry BEFORE INSERT ON ledger_entry
    FOR EACH ROW EXECUTE FUNCTION guard_dedicated_loan_entry();

CREATE OR REPLACE FUNCTION guard_transaction_account_effect_event() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT FROM financial_transaction WHERE id = NEW.financial_transaction_id AND status = 'SUCCESS'
        AND transaction_type IN ('ACCOUNT_INITIAL_FUNDING', 'ACCOUNT_TRANSFER', 'DEBIT_CARD_PURCHASE',
            'CREDIT_CARD_PAYMENT', 'CREDIT_CARD_CREDIT_SETTLEMENT', 'LOAN_DISBURSEMENT', 'LOAN_PAYMENT')) THEN
        RAISE EXCEPTION 'Financial event cannot change a customer account balance' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE OR REPLACE FUNCTION guard_branch_movement_event() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT FROM financial_transaction WHERE id = NEW.financial_transaction_id AND status = 'SUCCESS'
        AND ((transaction_type = 'BRANCH_INITIAL_FUNDING' AND NEW.position_type = 'BRANCH_FUNDS')
            OR transaction_type IN ('LOAN_DISBURSEMENT', 'LOAN_PAYMENT')
            OR (transaction_type IN ('ACCOUNT_INITIAL_FUNDING', 'ACCOUNT_TRANSFER', 'DEBIT_CARD_PURCHASE',
                'CREDIT_CARD_PAYMENT', 'CREDIT_CARD_CREDIT_SETTLEMENT') AND NEW.position_type = 'CUSTOMER_DEPOSIT_POSITION'))) THEN
        RAISE EXCEPTION 'Financial event cannot move a branch position' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

ALTER TABLE otp_challenge DROP CONSTRAINT chk_otp_challenge_purpose;
ALTER TABLE otp_challenge ADD CONSTRAINT chk_otp_challenge_purpose CHECK (
    purpose IN ('REGISTER_CUSTOMER', 'FORGOT_USER_ID', 'FORGOT_PASSWORD', 'LOGIN',
        'CHANGE_PASSWORD', 'CUSTOMER_PHONE_NUMBER_CHANGE', 'CUSTOMER_EMAIL_CHANGE_CURRENT',
        'CUSTOMER_EMAIL_CHANGE_NEW', 'UPI_TRANSFER', 'TELEGRAM_UNLINK', 'ADMIN_CREATE_MANAGER', 'ADMIN_CREATE_ADMIN',
        'ADMIN_REISSUE_INVITATION', 'EMPLOYEE_CHANGE_PASSWORD', 'CUSTOMER_ACCOUNT_SUSPENSION',
        'CUSTOMER_ACCOUNT_REACTIVATION', 'CUSTOMER_TRANSFER_AUTHORIZATION',
        'CUSTOMER_BENEFICIARY_CREATION', 'CUSTOMER_UPI_PIN_MANAGEMENT', 'CUSTOMER_DEBIT_CARD_ACTIVATION',
        'CUSTOMER_DEBIT_CARD_PIN_MANAGEMENT', 'CUSTOMER_DEBIT_CARD_SERVICING',
        'CUSTOMER_CREDIT_CARD_ACTIVATION', 'CUSTOMER_CREDIT_CARD_PIN', 'CUSTOMER_CREDIT_CARD_CONTROLS',
        'CUSTOMER_CREDIT_CARD_BLOCK', 'CUSTOMER_CREDIT_CARD_UNBLOCK', 'CUSTOMER_CREDIT_CARD_PURCHASE',
        'CUSTOMER_CREDIT_CARD_LIMIT', 'CUSTOMER_CREDIT_CARD_AUTOPAY', 'CUSTOMER_CREDIT_CARD_REPAYMENT',
        'CUSTOMER_CREDIT_CARD_CREDIT_SETTLEMENT', 'CUSTOMER_LOAN_MANDATE', 'CUSTOMER_LOAN_OFFER_ACCEPTANCE',
        'CUSTOMER_LOAN_PAYMENT_ACCOUNT', 'CUSTOMER_LOAN_EMI_PAYMENT')
);

ALTER TABLE otp_challenge DROP CONSTRAINT chk_loan_mandate_otp_binding;
ALTER TABLE otp_challenge ADD CONSTRAINT chk_loan_mandate_otp_binding CHECK (
    purpose NOT IN ('CUSTOMER_LOAN_MANDATE', 'CUSTOMER_LOAN_OFFER_ACCEPTANCE',
        'CUSTOMER_LOAN_PAYMENT_ACCOUNT', 'CUSTOMER_LOAN_EMI_PAYMENT') OR (
        user_account_id IS NOT NULL AND target_email IS NOT NULL
        AND request_fingerprint IS NOT NULL AND idempotency_key IS NOT NULL
        AND ((status = 'CONSUMED' AND context_payload IS NULL)
            OR (status IN ('PENDING', 'VERIFIED') AND context_payload IS NOT NULL
                AND context_payload ?& array['loanSubjectId', 'generation', 'authRevision']
                AND jsonb_typeof(context_payload->'loanSubjectId') = 'string'
                AND jsonb_typeof(context_payload->'generation') = 'string'
                AND jsonb_typeof(context_payload->'authRevision') = 'string'
                AND context_payload->>'loanSubjectId' ~ '^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$'
                AND context_payload->>'generation' ~ '^[0-9a-f]{64}$'
                AND context_payload->>'authRevision' ~ '^[0-9]+$'))
    )
);

CREATE FUNCTION validate_emi_allocations(event_id UUID, contract loan, method TEXT, posted_at TIMESTAMPTZ,
    principal_paid NUMERIC, interest_paid NUMERIC, charges_paid NUMERIC) RETURNS BOOLEAN LANGUAGE SQL AS $$
    WITH allocations AS (
        SELECT a.*, e.installment_number, e.status, e.paid_at, e.principal AS scheduled_principal,
            e.interest AS scheduled_interest, e.due_date
        FROM loan_payment_allocation a JOIN loan_emi e ON e.id = a.installment_id
        WHERE a.financial_transaction_id = event_id
    )
    SELECT (SELECT count(*) FROM allocations) > 0
        AND (method <> 'LOAN_EMI_DUE' OR (SELECT count(*) FROM allocations) = 1)
        AND (SELECT max(installment_number) - min(installment_number) + 1 = count(*) FROM allocations)
        AND (SELECT (sum(principal), sum(interest), sum(charges)) = (principal_paid, interest_paid, charges_paid) FROM allocations)
        AND NOT EXISTS (SELECT FROM allocations a WHERE a.status <> 'PAID' OR a.paid_at IS DISTINCT FROM posted_at
            OR (a.principal, a.interest) <> (a.scheduled_principal, a.scheduled_interest)
            OR (a.due_date > (posted_at AT TIME ZONE 'Asia/Kolkata')::date) <> (method = 'LOAN_EMI_ADVANCE')
            OR a.charges <> CASE WHEN a.due_date + contract.late_charge_days <= (posted_at AT TIME ZONE 'Asia/Kolkata')::date
                THEN contract.overdue_fee ELSE 0 END)
        AND NOT EXISTS (SELECT FROM loan_emi e WHERE e.loan_id = contract.id
            AND e.installment_number < (SELECT min(installment_number) FROM allocations) AND e.status = 'PENDING')
$$;

CREATE FUNCTION validate_loan_payment() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    payment loan_payment%ROWTYPE;
    contract loan%ROWTYPE;
    source account%ROWTYPE;
    funds_code TEXT;
    backing_code TEXT;
    liability_code TEXT;
BEGIN
    SELECT * INTO STRICT payment FROM loan_payment WHERE financial_transaction_id = NEW.id;
    SELECT * INTO STRICT contract FROM loan WHERE id = payment.loan_id;
    SELECT * INTO STRICT source FROM account WHERE id = payment.source_account_id;
    IF source.status <> 'ACTIVE' OR source.branch_id <> payment.source_branch_id
        OR contract.servicing_branch_id <> payment.servicing_branch_id
        OR NEW.transaction_at < contract.originated_at
        OR NEW.amount <> payment.principal + payment.interest + payment.charges
        OR NOT has_consumed_loan_proof(payment.customer_id, payment.proof_ref, 'CUSTOMER_LOAN_EMI_PAYMENT',
            payment.submission_digest, NEW.transaction_at)
        OR NOT EXISTS (SELECT FROM audit_log WHERE entity_type = 'FINANCIAL_TRANSACTION' AND entity_id = NEW.id::text
            AND action = CASE WHEN NEW.status = 'SUCCESS' THEN 'LOAN_PAYMENT_POSTED' ELSE 'LOAN_PAYMENT_DECLINED' END)
        OR EXISTS (SELECT FROM central_ledger_movement WHERE financial_transaction_id = NEW.id)
        OR EXISTS (
            WITH expected(kind, reference, label) AS (
                VALUES ('LOAN', contract.id::text, contract.id::text), ('ACCOUNT', source.id::text, source.account_number)
            ), actual AS (
                SELECT party_type, party_reference, display_snapshot FROM transaction_party WHERE financial_transaction_id = NEW.id
            )
            (SELECT * FROM expected EXCEPT ALL SELECT * FROM actual)
            UNION ALL
            (SELECT * FROM actual EXCEPT ALL SELECT * FROM expected)
        ) THEN
        RAISE EXCEPTION 'Loan payment context does not reconcile' USING ERRCODE = '23514';
    END IF;

    IF NEW.status = 'FAILED' THEN
        IF NEW.failure_reason <> 'INSUFFICIENT_FUNDS' OR source.balance >= NEW.amount
            OR EXISTS (SELECT FROM loan_payment_allocation WHERE financial_transaction_id = NEW.id)
            OR EXISTS (SELECT FROM transaction_account_effect WHERE financial_transaction_id = NEW.id)
            OR EXISTS (SELECT FROM branch_financial_movement WHERE financial_transaction_id = NEW.id)
            OR EXISTS (SELECT FROM ledger_entry WHERE financial_transaction_id = NEW.id) THEN
            RAISE EXCEPTION 'Failed loan payments cannot move funds' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;

    funds_code := 'BRANCH_FUNDS:' || contract.servicing_branch_id;
    backing_code := 'CUSTOMER_DEPOSIT_BACKING:' || source.branch_id;
    liability_code := 'CUSTOMER_DEPOSIT_LIABILITY:' || source.branch_id;
    IF NEW.fee_amount <> payment.charges OR contract.serviced_at IS DISTINCT FROM NEW.transaction_at
        OR NOT validate_emi_allocations(NEW.id, contract, NEW.payment_method, NEW.transaction_at,
            payment.principal, payment.interest, payment.charges)
        OR contract.outstanding_principal <> coalesce((SELECT sum(principal) FROM loan_emi
            WHERE loan_id = contract.id AND status = 'PENDING'), 0)
        OR source.balance_change_transaction_id IS DISTINCT FROM NEW.recording_transaction_id
        OR (SELECT count(*) FROM transaction_account_effect WHERE financial_transaction_id = NEW.id) <> 1
        OR NOT EXISTS (SELECT FROM transaction_account_effect WHERE financial_transaction_id = NEW.id
            AND account_id = source.id AND direction = 'DEBIT' AND amount = NEW.amount AND resulting_balance = source.balance)
        OR (SELECT count(*) FROM branch_financial_movement WHERE financial_transaction_id = NEW.id) <> 2
        OR NOT EXISTS (SELECT FROM branch_financial_movement m JOIN branch_financial_position p USING (branch_id)
            JOIN ledger_account a ON a.id = p.funding_account_id
            WHERE m.financial_transaction_id = NEW.id AND m.branch_id = contract.servicing_branch_id
                AND m.position_type = 'BRANCH_FUNDS' AND m.direction = 'INCREASE' AND m.amount = NEW.amount
                AND m.resulting_position = a.balance AND a.account_code = funds_code)
        OR NOT EXISTS (SELECT FROM branch_financial_movement m JOIN branch_financial_position p USING (branch_id)
            WHERE m.financial_transaction_id = NEW.id AND m.branch_id = source.branch_id
                AND m.position_type = 'CUSTOMER_DEPOSIT_POSITION' AND m.direction = 'DECREASE'
                AND m.amount = NEW.amount AND m.resulting_position = p.customer_deposit_position
                AND p.deposit_change_transaction_id = NEW.recording_transaction_id
                AND p.customer_deposit_position = (SELECT balance FROM ledger_account WHERE account_code = backing_code)
                AND p.customer_deposit_position = (SELECT balance FROM ledger_account WHERE account_code = liability_code))
    THEN
        RAISE EXCEPTION 'Loan payment effects do not reconcile' USING ERRCODE = '23514';
    END IF;

    IF EXISTS (SELECT FROM ledger_entry e JOIN ledger_account a ON a.id = e.ledger_account_id
        WHERE e.financial_transaction_id = NEW.id AND (
            a.status <> 'ACTIVE' OR a.balance_change_transaction_id IS DISTINCT FROM NEW.recording_transaction_id
        )) OR EXISTS (
        WITH expected(code, side, amount) AS (
            VALUES (liability_code, 'DEBIT', NEW.amount), (backing_code, 'CREDIT', NEW.amount),
                (funds_code, 'DEBIT', NEW.amount), ('LOAN_RECEIVABLES', 'CREDIT', payment.principal)
            UNION ALL SELECT 'LOAN_INTEREST_INCOME', 'CREDIT', payment.interest WHERE payment.interest > 0
            UNION ALL SELECT 'FEE_INCOME', 'CREDIT', payment.charges WHERE payment.charges > 0
        ), actual AS (
            SELECT a.account_code, e.entry_type, e.amount FROM ledger_entry e JOIN ledger_account a ON a.id = e.ledger_account_id
            WHERE e.financial_transaction_id = NEW.id
        )
        (SELECT * FROM expected EXCEPT ALL SELECT * FROM actual)
        UNION ALL
        (SELECT * FROM actual EXCEPT ALL SELECT * FROM expected)
    ) THEN
        RAISE EXCEPTION 'Invalid loan payment journal' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE CONSTRAINT TRIGGER validate_loan_payment AFTER INSERT ON financial_transaction
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.transaction_type = 'LOAN_PAYMENT')
    EXECUTE FUNCTION validate_loan_payment();

CREATE FUNCTION guard_loan_payment_link() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT FROM financial_transaction WHERE id = NEW.financial_transaction_id
        AND transaction_type = 'LOAN_PAYMENT') THEN
        RAISE EXCEPTION 'Loan payments require a loan payment financial event' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER guard_loan_payment_link BEFORE INSERT ON loan_payment
    FOR EACH ROW EXECUTE FUNCTION guard_loan_payment_link();
