INSERT INTO financial_transaction (id, transaction_reference, transaction_type, status, amount, transaction_at, created_at, remark)
VALUES ('d0000000-0000-4000-8000-000000000001', 'FIXTURE-INJECTION', 'CENTRAL_FUND_INJECTION', 'SUCCESS', 100, now(), now(), 'Legacy funding');
INSERT INTO transaction_party (id, financial_transaction_id, party_type, party_reference, display_snapshot)
VALUES (gen_random_uuid(), 'd0000000-0000-4000-8000-000000000001', 'CENTRAL_LEDGER', 'CENTRAL_FUNDING', 'Central Funding');
UPDATE ledger_account SET balance = 100, updated_at = now() WHERE account_code IN ('CENTRAL_FUNDING', 'SYSTEM_CAPITAL');
INSERT INTO ledger_entry (id, financial_transaction_id, ledger_account_id, entry_type, amount, entry_at)
SELECT gen_random_uuid(), 'd0000000-0000-4000-8000-000000000001', id,
    CASE WHEN account_type = 'ASSET' THEN 'DEBIT' ELSE 'CREDIT' END, 100, now()
FROM ledger_account WHERE account_code IN ('CENTRAL_FUNDING', 'SYSTEM_CAPITAL');
INSERT INTO central_ledger_movement VALUES ('d0000000-0000-4000-8000-000000000001', 0, 100);
-- fixture transaction --
INSERT INTO branch (id, branch_code, name, address, current_manager_id, status, created_at, updated_at)
SELECT 'd0000000-0000-4000-8000-000000000010', 'DEBIT-LEGACY', 'Legacy debit branch', 'Legacy fixture', id, 'ACTIVE', now(), now()
FROM employee WHERE user_account_role = 'MANAGER';
INSERT INTO branch_manager_assignment (id, branch_id, manager_id, assigned_at, status)
SELECT 'd0000000-0000-4000-8000-000000000011', id, current_manager_id, now(), 'ACTIVE'
FROM branch WHERE branch_code = 'DEBIT-LEGACY';
INSERT INTO ledger_account (id, account_code, account_name, account_type, status, balance, created_at, updated_at, branch_id)
SELECT gen_random_uuid(), kind || ':' || id, label, account_type, 'ACTIVE', 0, now(), now(), id
FROM branch CROSS JOIN (VALUES ('BRANCH_FUNDS', 'Branch Funds', 'ASSET'),
    ('CUSTOMER_DEPOSIT_BACKING', 'Deposit Backing', 'ASSET'),
    ('CUSTOMER_DEPOSIT_LIABILITY', 'Customer Deposits', 'LIABILITY')) AS p(kind, label, account_type)
WHERE branch_code = 'DEBIT-LEGACY';
INSERT INTO branch_financial_position (branch_id, funding_account_id, customer_deposit_position, created_at, updated_at)
SELECT branch_id, id, 0, now(), now() FROM ledger_account WHERE account_code = 'BRANCH_FUNDS:d0000000-0000-4000-8000-000000000010';
INSERT INTO financial_transaction (id, transaction_reference, transaction_type, status, amount, transaction_at, created_at)
VALUES ('d0000000-0000-4000-8000-000000000002', 'FIXTURE-BRANCH', 'BRANCH_INITIAL_FUNDING', 'SUCCESS', 5, now(), now());
INSERT INTO branch_initial_funding (branch_id, financial_transaction_id, assignment_id, branch_name, branch_address)
SELECT id, 'd0000000-0000-4000-8000-000000000002', 'd0000000-0000-4000-8000-000000000011', name, address
FROM branch WHERE branch_code = 'DEBIT-LEGACY';
INSERT INTO transaction_party (id, financial_transaction_id, party_type, party_reference, display_snapshot)
VALUES (gen_random_uuid(), 'd0000000-0000-4000-8000-000000000002', 'CENTRAL_LEDGER', 'CENTRAL_FUNDING', 'Central Funding'),
    (gen_random_uuid(), 'd0000000-0000-4000-8000-000000000002', 'BRANCH', 'd0000000-0000-4000-8000-000000000010', 'Legacy debit branch');
UPDATE ledger_account SET balance = CASE WHEN branch_id IS NULL THEN 95 ELSE 5 END, updated_at = now()
WHERE account_code IN ('CENTRAL_FUNDING', 'BRANCH_FUNDS:d0000000-0000-4000-8000-000000000010');
INSERT INTO ledger_entry (id, financial_transaction_id, ledger_account_id, entry_type, amount, entry_at)
SELECT gen_random_uuid(), 'd0000000-0000-4000-8000-000000000002', id,
    CASE WHEN branch_id IS NULL THEN 'CREDIT' ELSE 'DEBIT' END, 5, now()
FROM ledger_account WHERE account_code IN ('CENTRAL_FUNDING', 'BRANCH_FUNDS:d0000000-0000-4000-8000-000000000010');
INSERT INTO central_ledger_movement VALUES ('d0000000-0000-4000-8000-000000000002', 100, 95);
INSERT INTO branch_financial_movement VALUES (gen_random_uuid(), 'd0000000-0000-4000-8000-000000000002',
    'd0000000-0000-4000-8000-000000000010', 'BRANCH_FUNDS', 'INCREASE', 5, 0, 5);
-- fixture transaction --
INSERT INTO account (id, customer_id, branch_id, account_type, balance, status, created_at, updated_at)
SELECT 'd0000000-0000-4000-8000-000000000020', id, 'd0000000-0000-4000-8000-000000000010', 'SAVINGS', 0, 'ACTIVE', now(), now()
FROM customer;
INSERT INTO financial_transaction (id, transaction_reference, transaction_type, status, amount, transaction_at, created_at)
VALUES ('d0000000-0000-4000-8000-000000000003', 'FIXTURE-ACCOUNT', 'ACCOUNT_INITIAL_FUNDING', 'SUCCESS', 20, now(), now());
INSERT INTO account_opening_funding
SELECT 'd0000000-0000-4000-8000-000000000003', id, customer_id, branch_id FROM account
WHERE id = 'd0000000-0000-4000-8000-000000000020';
INSERT INTO transaction_party (id, financial_transaction_id, party_type, party_reference, display_snapshot)
VALUES (gen_random_uuid(), 'd0000000-0000-4000-8000-000000000003', 'CENTRAL_LEDGER', 'CENTRAL_FUNDING', 'Central Funding'),
    (gen_random_uuid(), 'd0000000-0000-4000-8000-000000000003', 'BRANCH', 'd0000000-0000-4000-8000-000000000010', 'Legacy debit branch');
INSERT INTO transaction_party (id, financial_transaction_id, party_type, party_reference, display_snapshot)
SELECT gen_random_uuid(), 'd0000000-0000-4000-8000-000000000003', 'ACCOUNT', id::text, account_number FROM account
WHERE id = 'd0000000-0000-4000-8000-000000000020';
UPDATE account SET balance = 20 WHERE id = 'd0000000-0000-4000-8000-000000000020';
UPDATE branch_financial_position SET customer_deposit_position = 20 WHERE branch_id = 'd0000000-0000-4000-8000-000000000010';
UPDATE ledger_account SET balance = CASE WHEN account_code = 'CENTRAL_FUNDING' THEN 75 ELSE 20 END, updated_at = now()
WHERE account_code IN ('CENTRAL_FUNDING', 'ACCOUNT_OPENING_EXPENSE',
    'CUSTOMER_DEPOSIT_BACKING:d0000000-0000-4000-8000-000000000010', 'CUSTOMER_DEPOSIT_LIABILITY:d0000000-0000-4000-8000-000000000010');
INSERT INTO ledger_entry (id, financial_transaction_id, ledger_account_id, entry_type, amount, entry_at)
SELECT gen_random_uuid(), 'd0000000-0000-4000-8000-000000000003', id,
    CASE WHEN account_code = 'CENTRAL_FUNDING' OR account_type = 'LIABILITY' THEN 'CREDIT' ELSE 'DEBIT' END, 20, now()
FROM ledger_account WHERE account_code IN ('CENTRAL_FUNDING', 'ACCOUNT_OPENING_EXPENSE',
    'CUSTOMER_DEPOSIT_BACKING:d0000000-0000-4000-8000-000000000010', 'CUSTOMER_DEPOSIT_LIABILITY:d0000000-0000-4000-8000-000000000010');
INSERT INTO central_ledger_movement VALUES ('d0000000-0000-4000-8000-000000000003', 95, 75);
INSERT INTO branch_financial_movement VALUES (gen_random_uuid(), 'd0000000-0000-4000-8000-000000000003',
    'd0000000-0000-4000-8000-000000000010', 'CUSTOMER_DEPOSIT_POSITION', 'INCREASE', 20, 0, 20);
INSERT INTO transaction_account_effect VALUES (gen_random_uuid(), 'd0000000-0000-4000-8000-000000000003',
    'd0000000-0000-4000-8000-000000000020', 'CREDIT', 20, 0, 20);
-- fixture transaction --
INSERT INTO financial_transaction (id, transaction_reference, transaction_type, status, amount, transaction_at, created_at,
    payment_method, debit_card_id, purchase_account_id, merchant_category, is_international, online_purchase, applied_fee_rate)
VALUES ('d0000000-0000-4000-8000-000000000004', 'FIXTURE-DEBIT', 'DEBIT_CARD_PURCHASE', 'SUCCESS', 4, now(), now(),
    'DEBIT_CARD', 'd0000000-0000-4000-8000-000000000030', 'd0000000-0000-4000-8000-000000000020', 'GENERAL', false, false, 0);
INSERT INTO transaction_party (id, financial_transaction_id, party_type, party_reference, display_snapshot)
SELECT gen_random_uuid(), 'd0000000-0000-4000-8000-000000000004', 'DEBIT_CARD', id::text, '************' || last_four
FROM debit_card WHERE id = 'd0000000-0000-4000-8000-000000000030';
INSERT INTO transaction_party (id, financial_transaction_id, party_type, party_reference, display_snapshot)
SELECT gen_random_uuid(), 'd0000000-0000-4000-8000-000000000004', 'ACCOUNT', id::text, account_number FROM account
WHERE id = 'd0000000-0000-4000-8000-000000000020';
INSERT INTO transaction_party (id, financial_transaction_id, party_type, party_reference, display_snapshot)
VALUES (gen_random_uuid(), 'd0000000-0000-4000-8000-000000000004', 'EXTERNAL_MERCHANT', 'SIMULATED', 'Legacy merchant');
UPDATE account SET balance = 16 WHERE id = 'd0000000-0000-4000-8000-000000000020';
UPDATE branch_financial_position SET customer_deposit_position = 16 WHERE branch_id = 'd0000000-0000-4000-8000-000000000010';
UPDATE ledger_account SET balance = CASE WHEN branch_id IS NULL THEN 4 ELSE 16 END, updated_at = now()
WHERE account_code IN ('CARD_PURCHASE_BACKING', 'MERCHANT_SETTLEMENT_CLEARING',
    'CUSTOMER_DEPOSIT_BACKING:d0000000-0000-4000-8000-000000000010', 'CUSTOMER_DEPOSIT_LIABILITY:d0000000-0000-4000-8000-000000000010');
INSERT INTO ledger_entry (id, financial_transaction_id, ledger_account_id, entry_type, amount, entry_at)
SELECT gen_random_uuid(), 'd0000000-0000-4000-8000-000000000004', id,
    CASE WHEN account_code = 'CARD_PURCHASE_BACKING' OR account_code LIKE 'CUSTOMER_DEPOSIT_LIABILITY:%' THEN 'DEBIT' ELSE 'CREDIT' END,
    4, now()
FROM ledger_account WHERE account_code IN ('CARD_PURCHASE_BACKING', 'MERCHANT_SETTLEMENT_CLEARING',
    'CUSTOMER_DEPOSIT_BACKING:d0000000-0000-4000-8000-000000000010', 'CUSTOMER_DEPOSIT_LIABILITY:d0000000-0000-4000-8000-000000000010');
INSERT INTO branch_financial_movement VALUES (gen_random_uuid(), 'd0000000-0000-4000-8000-000000000004',
    'd0000000-0000-4000-8000-000000000010', 'CUSTOMER_DEPOSIT_POSITION', 'DECREASE', 4, 20, 16);
INSERT INTO transaction_account_effect VALUES (gen_random_uuid(), 'd0000000-0000-4000-8000-000000000004',
    'd0000000-0000-4000-8000-000000000020', 'DEBIT', 4, 20, 16);
