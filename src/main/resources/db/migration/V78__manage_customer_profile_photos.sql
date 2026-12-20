CREATE TABLE profile_photo_storage (
    singleton boolean PRIMARY KEY CHECK (singleton),
    destination_fingerprint text NOT NULL CHECK (destination_fingerprint ~ '^[0-9a-f]{64}$')
);

CREATE TABLE profile_photo_object (
    revision uuid PRIMARY KEY,
    storage boolean NOT NULL DEFAULT true REFERENCES profile_photo_storage (singleton) CHECK (storage),
    sha256 text NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    state text NOT NULL CHECK (state IN ('PROVISIONAL', 'ACTIVE', 'RETIRED')),
    due_at timestamptz,
    lease_id uuid,
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts BETWEEN 0 AND 8),
    CHECK ((state = 'ACTIVE') = (due_at IS NULL)),
    CHECK (lease_id IS NULL OR state = 'RETIRED')
);

CREATE INDEX ix_profile_photo_object_due
    ON profile_photo_object (due_at, revision) WHERE state <> 'ACTIVE';

ALTER TABLE customer
    ADD COLUMN profile_photo_generation uuid,
    ADD COLUMN profile_photo_revision uuid REFERENCES profile_photo_object (revision),
    ADD COLUMN profile_photo_size integer,
    ADD COLUMN profile_photo_type text,
    ADD COLUMN profile_photo_updated_at timestamptz,
    ADD CONSTRAINT uq_customer_profile_photo_revision UNIQUE (profile_photo_revision),
    ADD CONSTRAINT chk_customer_profile_photo_metadata CHECK (
        (
            profile_photo_revision IS NULL AND profile_photo_size IS NULL
            AND profile_photo_type IS NULL AND profile_photo_updated_at IS NULL
            AND (profile_photo_generation IS NULL OR profile_photo_object_key IS NULL)
        ) OR (
            profile_photo_revision IS NOT NULL AND profile_photo_generation IS NOT NULL
            AND profile_photo_generation = profile_photo_revision
            AND profile_photo_object_key IS NOT NULL
            AND profile_photo_object_key = 'profile-photos/' || profile_photo_revision::text
            AND profile_photo_size IS NOT NULL AND profile_photo_size BETWEEN 1 AND 2097152
            AND profile_photo_type IS NOT NULL AND profile_photo_type = 'image/jpeg'
            AND profile_photo_updated_at IS NOT NULL AND isfinite(profile_photo_updated_at)
        )
    );

CREATE UNIQUE INDEX uq_customer_managed_profile_photo_key
    ON customer (profile_photo_object_key) WHERE profile_photo_revision IS NOT NULL;

-- Existing bare references retain their original value, including values that resemble managed keys.
CREATE FUNCTION reject_new_bare_managed_profile_photo() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.profile_photo_revision IS NULL
       AND NEW.profile_photo_object_key ~ '^profile-photos/[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$'
    THEN
        IF TG_OP = 'UPDATE' AND OLD.profile_photo_revision IS NULL
           AND NEW.profile_photo_object_key = OLD.profile_photo_object_key
        THEN
            RETURN NEW;
        END IF;
        RAISE EXCEPTION 'Managed profile photo metadata is required' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER customer_reject_new_bare_managed_profile_photo
    BEFORE INSERT OR UPDATE OF profile_photo_object_key, profile_photo_revision ON customer
    FOR EACH ROW EXECUTE FUNCTION reject_new_bare_managed_profile_photo();
