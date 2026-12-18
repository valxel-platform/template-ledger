-- Event ids already applied, so a duplicate delivery changes nothing. Pruned after
-- app.worker.dedup-retention (AppliedEventsPruner).
create table applied_events (
    event_id   text        primary key,
    topic      text        not null,
    partition  integer     not null,
    "offset"   bigint      not null,
    applied_at timestamptz not null default now()
);
create index applied_events_applied_at on applied_events (applied_at);
