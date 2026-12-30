-- Existing objects have no trusted checksum. Only rows already present can retain NULL.
ALTER TABLE statement_object
    ADD COLUMN content_sha256 BYTEA,
    ADD CONSTRAINT chk_statement_object_content_sha256 CHECK (
        content_sha256 IS NULL OR (
            octet_length(content_sha256) = 32 AND storage_account IS NOT NULL
        )
    );

CREATE FUNCTION guard_statement_object_checksum() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.content_sha256 IS NULL THEN
            RAISE EXCEPTION 'New statement artifacts require a content checksum' USING ERRCODE = '23514';
        END IF;
    ELSIF NEW.content_sha256 IS DISTINCT FROM OLD.content_sha256 THEN
        RAISE EXCEPTION 'Statement artifact checksum is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER guard_statement_object_checksum
    BEFORE INSERT OR UPDATE ON statement_object
    FOR EACH ROW EXECUTE FUNCTION guard_statement_object_checksum();
