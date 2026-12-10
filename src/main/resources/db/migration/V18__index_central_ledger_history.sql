CREATE INDEX idx_financial_transaction_central_history
    ON financial_transaction (transaction_at DESC, id DESC)
    WHERE status = 'SUCCESS' AND transaction_type = 'CENTRAL_FUND_INJECTION';
