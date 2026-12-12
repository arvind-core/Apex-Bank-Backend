CREATE SEQUENCE branch_ifsc_seq AS INTEGER MINVALUE 1 MAXVALUE 999999 NO CYCLE;

ALTER TABLE branch ADD COLUMN ifsc VARCHAR(11);

WITH ordered AS (
    SELECT id, row_number() OVER (ORDER BY created_at, id) AS sequence_number
    FROM branch
)
UPDATE branch b SET ifsc = 'APEX0' || lpad(ordered.sequence_number::TEXT, 6, '0')
FROM ordered WHERE ordered.id = b.id;

SELECT setval('branch_ifsc_seq', greatest(count(*), 1), count(*) > 0) FROM branch;

ALTER TABLE branch
    ALTER COLUMN ifsc SET DEFAULT ('APEX0' || lpad(nextval('branch_ifsc_seq')::TEXT, 6, '0')),
    ALTER COLUMN ifsc SET NOT NULL,
    ADD CONSTRAINT uk_branch_ifsc UNIQUE (ifsc),
    ADD CONSTRAINT chk_branch_ifsc CHECK (ifsc COLLATE "C" ~ '^APEX0[0-9]{6}$' AND ifsc <> 'APEX0000000');

ALTER SEQUENCE branch_ifsc_seq OWNED BY branch.ifsc;

CREATE FUNCTION reject_branch_ifsc_change() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Branch IFSC is immutable' USING ERRCODE = '23514';
END;
$$;

CREATE TRIGGER immutable_branch_ifsc BEFORE UPDATE OF ifsc ON branch
    FOR EACH ROW WHEN (OLD.ifsc IS DISTINCT FROM NEW.ifsc)
    EXECUTE FUNCTION reject_branch_ifsc_change();
