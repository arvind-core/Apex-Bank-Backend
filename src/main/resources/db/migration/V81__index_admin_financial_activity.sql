CREATE INDEX ix_financial_transaction_activity
    ON financial_transaction (status, transaction_at DESC, id DESC)
    INCLUDE (transaction_type);
