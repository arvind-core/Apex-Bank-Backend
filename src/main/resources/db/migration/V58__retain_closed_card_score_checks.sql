ALTER TABLE credit_card_billing_cycle
    ADD COLUMN closed_score_pending BOOLEAN NOT NULL DEFAULT false,
    ADD CONSTRAINT chk_credit_cycle_closed_score_pending CHECK (
        NOT closed_score_pending OR (
            status = 'PAID' AND billed_at IS NOT NULL AND assessed_at IS NULL
            AND closing_outstanding > 0 AND paid_amount = closing_outstanding
            AND remaining_principal = 0 AND remaining_charges = 0
        )
    );

CREATE INDEX ix_credit_cycle_closed_score_due ON credit_card_billing_cycle (due_date, id)
    WHERE closed_score_pending;

CREATE FUNCTION guard_closed_card_score_check() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.closed_score_pending AND NOT EXISTS (
        SELECT FROM credit_card
        WHERE id = NEW.credit_card_id AND status = 'CLOSED'
            AND updated_at < ((NEW.due_date + 1)::timestamp AT TIME ZONE 'Asia/Kolkata')
    ) THEN
        RAISE EXCEPTION 'Closed-card scoring requires pre-cutoff closure' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER guard_closed_card_score_check BEFORE INSERT OR UPDATE OF closed_score_pending
    ON credit_card_billing_cycle FOR EACH ROW EXECUTE FUNCTION guard_closed_card_score_check();

CREATE FUNCTION verify_credit_card_score_decision() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    cutoff TIMESTAMPTZ := (NEW.due_date + 1)::timestamp AT TIME ZONE 'Asia/Kolkata';
    activation TIMESTAMPTZ;
    expected_reason VARCHAR;
BEGIN
    IF NEW.closing_outstanding = 0 THEN
        RETURN NEW;
    END IF;
    SELECT changed_at INTO STRICT activation FROM configuration_history
    WHERE setting_key = 'trustScorePolicy' AND actor_id IS NULL;
    IF cutoff < activation THEN
        RETURN NEW;
    END IF;
    expected_reason := CASE
        WHEN OLD.closed_score_pending OR NEW.paid_at_cutoff >= NEW.closing_outstanding THEN 'STATEMENT_PAID_IN_FULL'
        WHEN NEW.minimum_due_missed THEN 'STATEMENT_MINIMUM_MISSED'
        ELSE 'STATEMENT_MINIMUM_MET'
    END;
    IF NOT EXISTS (
        SELECT FROM trust_score_history h
        JOIN trust_score s ON s.id = h.trust_score_id
        JOIN credit_card c ON c.id = NEW.credit_card_id AND c.customer_id = s.customer_id
        JOIN configuration_history p ON p.version = h.policy_version
        WHERE h.source_type = 'CREDIT_CARD_BILLING_CYCLE' AND h.source_id = NEW.id
            AND h.outcome_family = 'STATEMENT_REPAYMENT' AND h.effective_at = cutoff AND h.reason = expected_reason
            AND p.setting_key = 'trustScorePolicy' AND p.changed_at <= cutoff
    ) THEN
        RAISE EXCEPTION 'A statement score decision must match its card owner and cutoff outcome' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER verify_credit_card_score_decision
    AFTER UPDATE ON credit_card_billing_cycle
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    WHEN ((OLD.assessed_at IS NULL AND NEW.assessed_at IS NOT NULL)
        OR (OLD.closed_score_pending AND NOT NEW.closed_score_pending))
    EXECUTE FUNCTION verify_credit_card_score_decision();
