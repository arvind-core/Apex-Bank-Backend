ALTER TABLE loan_application
    DROP CONSTRAINT loan_application_status_check,
    ADD COLUMN manager_decision VARCHAR(32),
    ADD COLUMN reviewing_manager_id UUID REFERENCES employee(id),
    ADD COLUMN review_reason VARCHAR(300),
    ADD COLUMN reviewed_at TIMESTAMPTZ,
    ADD COLUMN offer_id UUID UNIQUE,
    ADD COLUMN offer_validity_policy_version BIGINT REFERENCES configuration_history(version),
    ADD COLUMN offer_valid_till TIMESTAMPTZ,
    ADD COLUMN approved_amount NUMERIC(19,2),
    ADD COLUMN offer_responded_at TIMESTAMPTZ,
    ADD CONSTRAINT loan_application_status_check CHECK (status IN (
        'PENDING_REVIEW', 'CANCELLED', 'OFFER_PENDING', 'ACCEPTED_AWAITING_FUNDS', 'REJECTED', 'DECLINED')),
    ADD CONSTRAINT chk_loan_review_shape CHECK (
        (manager_decision IS NULL AND reviewing_manager_id IS NULL AND reviewed_at IS NULL AND review_reason IS NULL
            AND status NOT IN ('REJECTED', 'DECLINED'))
        OR (manager_decision IS NOT NULL AND reviewing_manager_id IS NOT NULL AND reviewed_at IS NOT NULL
            AND reviewed_at >= created_at AND reviewed_at < valid_till AND reviewed_at <= updated_at
            AND ((manager_decision = 'REJECT' AND status = 'REJECTED' AND review_reason ~ '[^[:space:]]')
                OR (manager_decision = 'APPROVE_WITH_DIFFERENT_AMOUNT'
                    AND status IN ('OFFER_PENDING', 'ACCEPTED_AWAITING_FUNDS', 'DECLINED')))) IS TRUE),
    ADD CONSTRAINT chk_loan_offer_shape CHECK (
        (offer_id IS NULL AND offer_validity_policy_version IS NULL AND offer_valid_till IS NULL
            AND approved_amount IS NULL AND offer_responded_at IS NULL
            AND manager_decision IS DISTINCT FROM 'APPROVE_WITH_DIFFERENT_AMOUNT')
        OR (offer_id IS NOT NULL AND manager_decision = 'APPROVE_WITH_DIFFERENT_AMOUNT'
            AND offer_validity_policy_version IS NOT NULL AND offer_valid_till > reviewed_at AND isfinite(offer_valid_till)
            AND approved_amount BETWEEN 1 AND 10000000 AND approved_amount <> requested_amount
            AND ((status = 'OFFER_PENDING' AND offer_responded_at IS NULL)
                OR (status IN ('ACCEPTED_AWAITING_FUNDS', 'DECLINED') AND offer_responded_at BETWEEN reviewed_at AND updated_at
                    AND offer_responded_at < offer_valid_till))) IS TRUE);

CREATE INDEX ix_loan_application_branch_created ON loan_application(branch_id, created_at, id);
DROP INDEX ix_loan_application_expiry;
CREATE INDEX ix_loan_application_expiry ON loan_application((COALESCE(offer_valid_till, valid_till)), id)
    WHERE status IN ('PENDING_REVIEW', 'OFFER_PENDING');

CREATE OR REPLACE FUNCTION guard_loan_application() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    submitted_terms JSONB;
    validity JSONB;
    offer_validity JSONB;
BEGIN
    IF TG_OP = 'INSERT' THEN
        SELECT terms INTO STRICT submitted_terms FROM loan_product_version
        WHERE product_id = NEW.loan_product_id AND version = NEW.product_version;
        SELECT value INTO validity FROM configuration_history
        WHERE version = NEW.validity_policy_version AND setting_key = 'loanValidityPolicy';
        IF NEW.status <> 'PENDING_REVIEW' OR NEW.manager_decision IS NOT NULL OR validity IS NULL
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
            OR (OLD.status IN ('CANCELLED', 'ACCEPTED_AWAITING_FUNDS', 'REJECTED', 'DECLINED') AND NEW IS DISTINCT FROM OLD)
            OR (NEW.status <> OLD.status AND NOT (
                (OLD.status = 'PENDING_REVIEW' AND NEW.status IN ('OFFER_PENDING', 'CANCELLED', 'REJECTED'))
                OR (OLD.status = 'OFFER_PENDING' AND NEW.status IN ('ACCEPTED_AWAITING_FUNDS', 'DECLINED'))))
            OR (NEW.status <> OLD.status AND NEW.updated_at >= COALESCE(OLD.offer_valid_till, OLD.valid_till))
            OR (OLD.manager_decision IS NOT NULL AND
                (NEW.manager_decision, NEW.reviewing_manager_id, NEW.review_reason, NEW.reviewed_at,
                 NEW.offer_id, NEW.offer_validity_policy_version, NEW.offer_valid_till, NEW.approved_amount, NEW.branch_id)
                IS DISTINCT FROM
                (OLD.manager_decision, OLD.reviewing_manager_id, OLD.review_reason, OLD.reviewed_at,
                 OLD.offer_id, OLD.offer_validity_policy_version, OLD.offer_valid_till, OLD.approved_amount, OLD.branch_id))
            OR (NEW.status <> OLD.status AND NEW.status IN ('ACCEPTED_AWAITING_FUNDS', 'DECLINED')
                AND (OLD.offer_id IS NULL OR NEW.offer_responded_at IS DISTINCT FROM NEW.updated_at))
            OR (NEW.status = OLD.status AND
                (NEW.manager_decision, NEW.offer_responded_at) IS DISTINCT FROM (OLD.manager_decision, OLD.offer_responded_at))
            OR (NEW.status = 'CANCELLED' AND (OLD.status <> 'PENDING_REVIEW' OR NEW.updated_at >= OLD.valid_till))
            OR NEW.valid_till <> OLD.valid_till
            OR (NEW.destination_revision <> OLD.destination_revision AND NEW.destination_revision <> OLD.destination_revision + 1)
            OR ((NEW.disbursement_account_id, NEW.mandate_verified_at) IS DISTINCT FROM
                (OLD.disbursement_account_id, OLD.mandate_verified_at) AND NEW.destination_revision = OLD.destination_revision) THEN
            RAISE EXCEPTION 'Loan application terms or state transition are invalid' USING ERRCODE = '23514';
        END IF;
    END IF;
    IF TG_OP = 'UPDATE' AND OLD.status = 'PENDING_REVIEW' AND NEW.status IN ('OFFER_PENDING', 'REJECTED') THEN
        IF NEW.reviewed_at IS DISTINCT FROM NEW.updated_at
            OR (NEW.status = 'REJECTED' AND NEW.manager_decision IS DISTINCT FROM 'REJECT')
            OR (NEW.status = 'OFFER_PENDING' AND NEW.manager_decision IS DISTINCT FROM 'APPROVE_WITH_DIFFERENT_AMOUNT') THEN
            RAISE EXCEPTION 'Loan review evidence is required' USING ERRCODE = '23514';
        END IF;
        IF NEW.status = 'OFFER_PENDING' THEN
            SELECT terms INTO STRICT submitted_terms FROM loan_product_version
            WHERE product_id = NEW.loan_product_id AND version = NEW.product_version;
            SELECT value INTO offer_validity FROM configuration_history
            WHERE version = NEW.offer_validity_policy_version AND setting_key = 'loanValidityPolicy';
            IF offer_validity IS NULL OR NEW.disbursement_account_id IS NULL
                OR NEW.offer_valid_till - NEW.reviewed_at <> make_interval(hours => 24 * (offer_validity->>'revisedOfferValidityDays')::integer)
                OR NEW.approved_amount NOT BETWEEN (submitted_terms->>'minimum_amount')::numeric
                    AND (submitted_terms->>'maximum_amount')::numeric THEN
                RAISE EXCEPTION 'Loan offer does not match its frozen terms or validity policy' USING ERRCODE = '23514';
            END IF;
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
        'CUSTOMER_CREDIT_CARD_CREDIT_SETTLEMENT', 'CUSTOMER_LOAN_MANDATE', 'CUSTOMER_LOAN_OFFER_ACCEPTANCE')
);

ALTER TABLE otp_challenge DROP CONSTRAINT chk_loan_mandate_otp_binding;
ALTER TABLE otp_challenge ADD CONSTRAINT chk_loan_mandate_otp_binding CHECK (
    purpose NOT IN ('CUSTOMER_LOAN_MANDATE', 'CUSTOMER_LOAN_OFFER_ACCEPTANCE') OR (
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
