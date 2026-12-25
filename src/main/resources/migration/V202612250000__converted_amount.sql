-- 0.2.0: the hryvnia monobank took for a EUR or USD charge, or gave back for its refund, in kopiykas (design A5).
-- Safe to run again, and on a schema made by 0.2.0's ddl-postgresql.sql.
alter table monobank_transactions
    add column if not exists converted_amount_minor bigint;
alter table monobank_transactions
    drop constraint if exists monobank_transactions_converted_amount_ck;
alter table monobank_transactions
    add constraint monobank_transactions_converted_amount_ck check (converted_amount_minor >= 0);
