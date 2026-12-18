-- Tests only: the read model of the test-only probe handler (probe/ProbeSavedHandler).
create table probes (
    id               text        primary key,
    name             text        not null,
    message          text        not null,
    event_id         text        not null,
    source_partition integer     not null,
    source_offset    bigint      not null,
    updated_at       timestamptz not null
);
