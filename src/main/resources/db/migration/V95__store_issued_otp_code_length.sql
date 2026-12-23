-- A historical hash cannot supply its code length. Keep existing rows unknown until rotation.
ALTER TABLE otp_challenge
    ADD COLUMN code_length INTEGER CHECK (code_length BETWEEN 4 AND 8);
