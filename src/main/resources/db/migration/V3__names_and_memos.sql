-- What people and agents call an account, and what each transfer was for and what proposed it.
-- Kept in the database only: never in logs, spans or the audit trail (which gets the draft's id).

alter table ledger_accounts
    add column name    text,                         -- for display ("Ops wallet")
    add column aliases text[] not null default '{}'; -- other names, lowercase ("ops", "operating account")
create index ledger_accounts_aliases on ledger_accounts using gin (aliases);

alter table ledger_transfers
    add column memo  text,  -- what it's for, in the requester's words
    add column draft text;  -- the draft (an agent's the person confirmed, a form's) that proposed it

-- Replaced, not dropped, so the services' read-only grants stay: new columns go at the end.
create or replace view ledger_balances as
select id as account_id, book, currency, normal, balance,
       case when normal = 'DEBIT' then balance else -balance end as available,
       name, aliases
from ledger_accounts;

create or replace view ledger_statement as
select e.account_id, t.id as transfer_id, e.seq, e.side, e.amount, t.reverses, t.decided_at as posted_at,
       t.memo, t.draft, t.requested_by
from ledger_entries e join ledger_transfers t on t.id = e.transfer_id;
