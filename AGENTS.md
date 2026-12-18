# Working on this repo

Built from the Valxel template for a ledger (Java 21, Spring Kafka, Postgres): double-entry, applied from events. README.md
explains the design; this file is what to know before changing it.

## Commands

```bash
./gradlew test        # unit and integration tests; needs Docker for Postgres and Kafka
./gradlew check
```

Run them before you call a change done.

## Where a change goes

| To change | Edit |
| --- | --- |
| What may post: balance, currency and reversal rules | `ledger/Posting.java` (pure, unit-tested in `PostingTest`) |
| What a request carries and how it's applied | `ledger/TransferRequestedHandler.java`, `ledger/AccountOpenedHandler.java` |
| The store and the views services read | a new migration (add view columns at the end: `create or replace` keeps grants) in `src/main/resources/db/migration/` (never edit an applied one) |
| What the image is checked against | `conformance.yaml` |

## Conventions

- Money is whole minor units in a `long`, never a float. Overflow rejects the transfer (`Math.addExact`).
- The ledger is append-only: never update or delete a transfer or an entry. Fix a mistake with a
  reversal. A migration that changes what's already posted needs a review against ADR 0008.
- A broken contract is an `InvalidEventException` (dead letters); a broken rule is a rejected transfer
  with a reason code. Reasons are codes, never data.
- Every outcome is audited (`Auditor`, ids only) and counted as a product event.
- No account holder's name, amount or account id in logs, spans or error reports: transfer ids only.
- Posting is behind `<product>.ledger.posting`; new behaviour goes behind its own flag.

## Don't edit

- `src/test/java/com/valxel/worker/probe/` and `src/test/resources/db/migration/V900__probes.sql`: the
  test-only handler the platform's own tests drive.
- Platform packages (`audit`, `json`, `events`, `flags`, `outcomes`, `observability`) and `contracts/audit/`: change them in the template,
  not per product.
- `.github/workflows/security.yml` and `.github/scripts/`: managed by the platform.
