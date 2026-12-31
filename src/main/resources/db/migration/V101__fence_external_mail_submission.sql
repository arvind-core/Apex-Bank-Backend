ALTER TABLE notification_delivery ADD COLUMN submission_started boolean NOT NULL DEFAULT false;
ALTER TABLE recovered_login_id_delivery ADD COLUMN submission_started boolean NOT NULL DEFAULT false,
    ADD COLUMN acceptance_uncertain boolean NOT NULL DEFAULT false;

-- A legacy in-flight claim could already have submitted. Never retry it after
-- the lease. A historical unknown result must not become deliverable again.
UPDATE notification_delivery SET submission_started = true WHERE status = 'SENDING';
UPDATE notification_delivery
SET status = 'FAILED', lease_owner = NULL, failure_code = 'ACCEPTANCE_UNKNOWN', submission_started = false
WHERE acceptance_uncertain AND status IN ('READY', 'PUBLISHING', 'QUEUED', 'SENDING');

UPDATE recovered_login_id_delivery SET submission_started = true
WHERE completed_at IS NULL AND lease_token IS NOT NULL;

ALTER TABLE notification_delivery ADD CONSTRAINT notification_submission_requires_claim
    CHECK (NOT submission_started OR status = 'SENDING');
ALTER TABLE recovered_login_id_delivery ADD CONSTRAINT recovery_submission_requires_claim
    CHECK (NOT submission_started OR lease_token IS NOT NULL),
    ADD CONSTRAINT recovery_uncertainty_is_terminal
    CHECK (NOT acceptance_uncertain OR completed_at IS NOT NULL);
