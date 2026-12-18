-- The ledger (com.valxel.worker.ledger): accounts, transfers and their entries, double-entry.
-- Balances are signed, debits positive; ledger_accounts.balance is the sum of the account's entries,
-- kept in the same transaction as each posting (ledger_balance_check shows any difference).

create table ledger_accounts (
    id             text        primary key,
    book           text        not null,
    currency       char(3)     not null,
    normal         text        not null check (normal in ('DEBIT', 'CREDIT')),
    allow_negative boolean     not null,
    balance        bigint      not null default 0,
    name           text,                       -- what people call it ("Ops wallet"), for display
    aliases        text[]      not null default '{}', -- other names, lowercase ("ops", "operating account")
    opened_at      timestamptz not null default now()
);
create index ledger_accounts_book on ledger_accounts (book);
create index ledger_accounts_aliases on ledger_accounts using gin (aliases);

-- Every requested transfer, posted or rejected (with why): the requester reads its outcome here.
create table ledger_transfers (
    id               text        primary key,
    book             text        not null,
    status           text        not null check (status in ('posted', 'rejected')),
    reason           text,
    reverses         text        unique references ledger_transfers (id),
    requested_by     text        not null,
    memo             text,                    -- what it's for, in the requester's words
    draft            text,                    -- the draft (an agent's, a form's) that proposed it
    source_partition integer     not null,
    source_offset    bigint      not null,
    decided_at       timestamptz not null default now(),
    check ((status = 'posted') = (reason is null))
);

create table ledger_entries (
    transfer_id text   not null references ledger_transfers (id),
    seq         integer not null,
    account_id  text   not null references ledger_accounts (id),
    side        text   not null check (side in ('DEBIT', 'CREDIT')),
    amount      bigint not null check (amount > 0),
    primary key (transfer_id, seq)
);
create index ledger_entries_account on ledger_entries (account_id);

-- Append-only: a transfer or an entry is never changed or removed. A mistake is undone by a reversal,
-- a new transfer naming the one it reverses.
create function ledger_append_only() returns trigger language plpgsql as $$
begin
    raise exception 'the ledger is append-only: % on % is not allowed', tg_op, tg_table_name;
end $$;
create trigger ledger_transfers_append_only before update or delete on ledger_transfers
    for each statement execute function ledger_append_only();
create trigger ledger_entries_append_only before update or delete on ledger_entries
    for each statement execute function ledger_append_only();

-- What services read (with a read-only login): balances in each account's normal direction, and
-- each account's statement.
create view ledger_balances as
select id as account_id, book, currency, normal, name, aliases, balance,
       case when normal = 'DEBIT' then balance else -balance end as available
from ledger_accounts;

create view ledger_statement as
select e.account_id, t.id as transfer_id, e.seq, e.side, e.amount, t.memo, t.draft, t.requested_by, t.reverses,
       t.decided_at as posted_at
from ledger_entries e join ledger_transfers t on t.id = e.transfer_id;

-- Rows here mean an account's balance disagrees with its entries: it should always be empty.
create view ledger_balance_check as
select a.id as account_id, a.balance, coalesce(sum(case when e.side = 'DEBIT' then e.amount else -e.amount end), 0) as entries
from ledger_accounts a left join ledger_entries e on e.account_id = a.id
group by a.id, a.balance
having a.balance <> coalesce(sum(case when e.side = 'DEBIT' then e.amount else -e.amount end), 0);
