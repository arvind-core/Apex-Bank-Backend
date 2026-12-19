-- Existing rows predate the dedicated flow. New phone proofs and their transitions require its binding.
CREATE FUNCTION validate_mobile_replacement_otp_binding() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF (
        NEW.user_account_id IS NOT NULL AND NEW.target_email IS NOT NULL
        AND NEW.request_fingerprint IS NOT NULL AND NEW.idempotency_key IS NOT NULL
        AND ((NEW.status = 'CONSUMED' AND NEW.context_payload IS NULL)
            OR (NEW.status IN ('PENDING', 'VERIFIED') AND NEW.context_payload IS NOT NULL
                AND NEW.context_payload ?& ARRAY['userAccountId', 'generation', 'authRevision']
                AND NEW.context_payload - ARRAY['userAccountId', 'generation', 'authRevision'] = '{}'::jsonb
                AND jsonb_typeof(NEW.context_payload->'userAccountId') = 'string'
                AND NEW.context_payload->>'userAccountId' = NEW.user_account_id::text
                AND jsonb_typeof(NEW.context_payload->'authRevision') = 'string'
                AND NEW.context_payload->>'authRevision' ~ '^[1-9][0-9]*$'
                AND jsonb_typeof(NEW.context_payload->'generation') = 'string'
                AND NEW.context_payload->>'generation' ~
                    '^[0-9a-f]{64}:([0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}(,[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12})*)?$'))
    ) IS NOT TRUE THEN
        RAISE EXCEPTION 'Mobile replacement verification requires a purpose-bound context'
            USING ERRCODE = '23514', CONSTRAINT = 'chk_mobile_replacement_otp_binding';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER guard_mobile_replacement_otp_binding BEFORE INSERT OR UPDATE ON otp_challenge
    FOR EACH ROW WHEN (NEW.purpose = 'CUSTOMER_PHONE_NUMBER_CHANGE')
    EXECUTE FUNCTION validate_mobile_replacement_otp_binding();
