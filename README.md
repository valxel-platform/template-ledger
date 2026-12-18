# template-ledger

The Valxel template for a product's ledger: double-entry accounts and transfers in Postgres, applied
from events (Java 21, Spring Kafka). It's an event worker: a product's service publishes a transfer
request and writes nothing (VX-16); this applies it, in order, and records how it went.

| Event | Data | What happens |
| --- | --- | --- |
| `valxel.ledger.account.opened.v1` | `id`, `book`, `currency` (ISO 4217), `normal` (`debit` or `credit`), `allow_negative`, `name`, `aliases` | Opens the account. Its terms never change: opening it again changes only its name and aliases. |
| `valxel.ledger.transfer.requested.v1` | `id`, `book`, `requested_by`, `entries` (2 to 100: `account`, `side`, `amount` in whole minor units), `reverses`, `memo`, `draft` | Posts the transfer, or records it as rejected with a reason. `memo` (what it's for) and `draft` (what proposed it) stay with it and show in statements. |

**Ordering.** Producers key both events by `book`, so one book's events share a partition and are
applied one at a time, in order. That ordering is what makes the balance checks right. A busy book is
the throughput limit, so split books by tenant or region rather than using one for everything.

**The rules** (`ledger/Posting.java`). A transfer posts only if:
- its debits equal its credits, with at least one of each;
- every account exists, in the transfer's book and one currency;
- no account that disallows negative balances is taken below zero in its normal direction. A
  customer's wallet is credit-normal; cash is debit-normal. A transfer that adds to an already
  negative account is still allowed.

Otherwise it's rejected with a reason: `unbalanced`, `one_sided`, `unknown_account`, `other_book`,
`mixed_currency`, `insufficient_funds`, `too_large`, or for reversals `not_a_reversal`,
`nothing_to_reverse` or `already_reversed`. A request that breaks the contract (a missing field, an
amount that isn't a positive whole number) goes to the dead-letter topic, never half-applied.

**Append-only.** Transfers and entries can't be updated or deleted (database triggers). A mistake is
undone by a reversal: a new transfer with the same entries on the opposite sides, naming the one it
reverses. Each transfer can be reversed only once.

**Reading it.** A product's service reads the ledger with a read-only login, through these views:
- `ledger_balances`: each account's balance and its available amount;
- `ledger_statement`: each account's entries;
- `ledger_transfers`: each request's outcome;
- `ledger_balance_check`: should always be empty. A row means a balance disagrees with its entries.

**Records and money.** Every transfer, posted or rejected, is audited as `ledger.transfer.post`, on
behalf of the requester, with ids only. If the audit trail is down, the event waits and is retried.
Posting is behind the product's flag `<product>.ledger.posting`: with it off, transfers are rejected
(`flag_off`). A `payments` product's worker refuses to start without TLS to Kafka.

**With an agent.** A product can let people ask in plain words ("pay the March contractors $500
from the ops wallet"). The agent (template-agent) reads `ledger_balances` (by `name` or `aliases`)
and `ledger_statement` through an MCP server with the read-only login. It drafts the transfer, and the
person confirms. The product then publishes the request with the person as `requested_by`, their
words as `memo` and the draft's id as `draft`. The model never posts. The rules above decide, and a
rejection's reason code is what the agent explains back. Names and memos are the product's data:
they stay in the database, never in logs, spans or the audit trail.

Everything else (idempotent apply, dead letters, flags, product events, tracing, error reports) works
as in the event-worker template.
