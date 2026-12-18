CREATE TABLE loan_application (
    id UUID PRIMARY KEY,
    customer_id UUID NOT NULL REFERENCES customer(id),
    loan_product_id UUID NOT NULL,
    product_version BIGINT NOT NULL,
    validity_policy_version BIGINT NOT NULL REFERENCES configuration_history(version),
    branch_id UUID NOT NULL REFERENCES branch(id),
    disbursement_account_id UUID,
    mandate_verified_at TIMESTAMPTZ,
    destination_revision BIGINT NOT NULL DEFAULT 0 CHECK (destination_revision >= 0),
    requested_amount NUMERIC(19,2) NOT NULL CHECK (requested_amount BETWEEN 1 AND 10000000),
    requested_tenure_months INTEGER NOT NULL CHECK (requested_tenure_months BETWEEN 1 AND 360),
    submitted_age INTEGER NOT NULL CHECK (submitted_age BETWEEN 18 AND 100),
    submitted_trust_score INTEGER NOT NULL CHECK (submitted_trust_score BETWEEN 1 AND 100),
    status VARCHAR(32) NOT NULL CHECK (status IN ('PENDING_REVIEW', 'OFFER_PENDING', 'ACCEPTED_AWAITING_FUNDS', 'CANCELLED')),
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    valid_till TIMESTAMPTZ NOT NULL,
    FOREIGN KEY (loan_product_id, product_version) REFERENCES loan_product_version(product_id, version),
    FOREIGN KEY (disbursement_account_id, customer_id) REFERENCES account(id, customer_id),
    CHECK (isfinite(created_at) AND isfinite(updated_at) AND isfinite(valid_till)
        AND created_at < valid_till AND updated_at >= created_at),
    CHECK ((disbursement_account_id IS NULL AND mandate_verified_at IS NULL AND destination_revision = 0)
        OR (disbursement_account_id IS NOT NULL AND mandate_verified_at IS NOT NULL AND destination_revision > 0
            AND isfinite(mandate_verified_at) AND mandate_verified_at BETWEEN created_at AND updated_at))
);

CREATE UNIQUE INDEX uk_active_loan_application ON loan_application(customer_id, loan_product_id)
    WHERE status IN ('PENDING_REVIEW', 'OFFER_PENDING', 'ACCEPTED_AWAITING_FUNDS');
CREATE INDEX ix_loan_application_owner_created ON loan_application(customer_id, created_at, id);
CREATE INDEX ix_loan_application_owner_expiry ON loan_application(customer_id, valid_till, id);
CREATE INDEX ix_loan_application_expiry ON loan_application(valid_till, id)
    WHERE status IN ('PENDING_REVIEW', 'OFFER_PENDING');

CREATE FUNCTION guard_loan_application() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    submitted_terms JSONB;
    validity JSONB;
BEGIN
    IF TG_OP = 'INSERT' THEN
        SELECT terms INTO STRICT submitted_terms FROM loan_product_version
        WHERE product_id = NEW.loan_product_id AND version = NEW.product_version;
        SELECT value INTO validity FROM configuration_history
        WHERE version = NEW.validity_policy_version AND setting_key = 'loanValidityPolicy';
        IF NEW.status <> 'PENDING_REVIEW' OR validity IS NULL
            OR (submitted_terms->>'active')::boolean IS DISTINCT FROM true
            OR NEW.requested_amount NOT BETWEEN (submitted_terms->>'minimum_amount')::numeric
                AND (submitted_terms->>'maximum_amount')::numeric
            OR NEW.requested_tenure_months NOT BETWEEN (submitted_terms->>'minimum_tenure_months')::integer
                AND (submitted_terms->>'maximum_tenure_months')::integer
            OR NEW.submitted_age NOT BETWEEN (submitted_terms->>'minimum_age')::integer
                AND (submitted_terms->>'maximum_age')::integer
            OR NEW.submitted_trust_score < (submitted_terms->>'minimum_trust_score')::integer
            OR NEW.valid_till - NEW.created_at <> make_interval(hours => 24 * (validity->>'applicationValidityDays')::integer) THEN
            RAISE EXCEPTION 'Loan application does not match its submitted policies' USING ERRCODE = '23514';
        END IF;
    ELSE
        IF (NEW.id, NEW.customer_id, NEW.loan_product_id, NEW.product_version, NEW.validity_policy_version,
                NEW.requested_amount, NEW.requested_tenure_months, NEW.submitted_age, NEW.submitted_trust_score, NEW.created_at)
            IS DISTINCT FROM (OLD.id, OLD.customer_id, OLD.loan_product_id, OLD.product_version, OLD.validity_policy_version,
                OLD.requested_amount, OLD.requested_tenure_months, OLD.submitted_age, OLD.submitted_trust_score, OLD.created_at)
            OR NEW.updated_at < OLD.updated_at
            OR (OLD.status IN ('CANCELLED', 'ACCEPTED_AWAITING_FUNDS') AND NEW IS DISTINCT FROM OLD)
            OR (NEW.status = 'CANCELLED' AND (OLD.status <> 'PENDING_REVIEW' OR NEW.updated_at >= OLD.valid_till))
            OR (NEW.valid_till <> OLD.valid_till AND NOT (OLD.status = 'PENDING_REVIEW' AND NEW.status = 'OFFER_PENDING'))
            OR (NEW.destination_revision <> OLD.destination_revision AND NEW.destination_revision <> OLD.destination_revision + 1)
            OR ((NEW.disbursement_account_id, NEW.mandate_verified_at) IS DISTINCT FROM
                (OLD.disbursement_account_id, OLD.mandate_verified_at) AND NEW.destination_revision = OLD.destination_revision) THEN
            RAISE EXCEPTION 'Loan application terms or state transition are invalid' USING ERRCODE = '23514';
        END IF;
    END IF;
    IF NEW.disbursement_account_id IS NOT NULL
        AND (TG_OP = 'INSERT' OR (NEW.destination_revision, NEW.branch_id) IS DISTINCT FROM (OLD.destination_revision, OLD.branch_id))
        AND NOT EXISTS (SELECT 1 FROM account WHERE id = NEW.disbursement_account_id
                        AND customer_id = NEW.customer_id AND branch_id = NEW.branch_id AND status = 'ACTIVE') THEN
        RAISE EXCEPTION 'Loan destination must be an active owned account in the review branch' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER guard_loan_application BEFORE INSERT OR UPDATE ON loan_application
    FOR EACH ROW EXECUTE FUNCTION guard_loan_application();

CREATE FUNCTION guard_loan_application_delete() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.status NOT IN ('PENDING_REVIEW', 'OFFER_PENDING') THEN
        RAISE EXCEPTION 'Resolved loan applications cannot be deleted' USING ERRCODE = '23514';
    END IF;
    RETURN OLD;
END;
$$;

CREATE TRIGGER guard_loan_application_delete BEFORE DELETE ON loan_application
    FOR EACH ROW EXECUTE FUNCTION guard_loan_application_delete();
CREATE TRIGGER permanent_loan_application_history BEFORE TRUNCATE ON loan_application
    FOR EACH STATEMENT EXECUTE FUNCTION reject_loan_product_history_mutation();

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
        'CUSTOMER_CREDIT_CARD_CREDIT_SETTLEMENT', 'CUSTOMER_LOAN_MANDATE')
);

ALTER TABLE otp_challenge ADD CONSTRAINT chk_loan_mandate_otp_binding CHECK (
    purpose <> 'CUSTOMER_LOAN_MANDATE' OR (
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
